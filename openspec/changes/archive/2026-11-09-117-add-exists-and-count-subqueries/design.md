# Design

## Context

See proposal.md for motivation and scope. Change 116 is archived (`archive/2026-11-09-116-add-optional-match`); changes 118 and 118.1 (`id()`, filter selection) were archived on 2026-11-03, so LSQB q9's `id(person1) <> id(person3)` already binds. Inspection on 2026-11-09 found the starting points below. Java paths are under each module's main package. Native paths are under `ladybug/` at `v0.22.1`, a modified Kùzu fork, so only the tag is evidence.

Maintainer decisions of 2026-11-09, taken before this design:
- **NOT moves into 117.** `NOT` was rejected by the binder (`ExpressionBinder.java:101`, main spec "Unsupported binder categories") and owned by change 119, while this change needs negated patterns. Three-valued `NOT` now belongs to 117, and 119's proposal no longer lists it.
- **Value keys stay out.** Joins on keys that are not node internal IDs keep failing at mapping, as change 116 accepted (its P2). No change in the order table owns value-keyed joins yet.

Starting points:
- **Parser.**
  - The copied grammar already has both rules: `oC_Atom` includes `oC_PathPatterns | oC_ExistCountSubquery` (`parser/src/antlr4/Cypher.g4:887-888`); `oC_PathPatterns` needs at least one hop (`:954`); `oC_ExistCountSubquery : (EXISTS | COUNT) SP? '{' SP? MATCH SP? oC_Pattern ( SP? oC_Where )? ( SP? iC_Hint )? SP? '}'` (`:957`). The short form without `MATCH` is a syntax error.
  - `Transformer.transformAtom` throws `UnsupportedSyntax.PATTERN_EXPRESSION` (91) at `:754` and `SUBQUERY` (90) at `:756`, both in the EXPRESSION category (`LBJ-parser-unsupported-expressions`). `ParserContractsTest:74` counts 44 entries. The corpus pins `unsupported-subquery` and `unsupported-pattern-expression` (`fixtures/native-v49/parser/corpus.yaml:635-644`).
  - No parsed subquery class exists. `ExpressionType.SUBQUERY(190)` exists (`NativeEnumCodesTest:31`).
  - Native: `transformExistCountSubquery` (`transform_expression.cpp:565-577`) builds `ParsedSubqueryExpression(type, ctx.getText())` with pattern elements, WHERE and hint. `transformPathPattern` (`:554-563`) turns a bare pattern into an `EXISTS` subquery without WHERE. `SubqueryType { COUNT = 1, EXISTS = 2 }` (`subquery_type.h:8-10`).
- **Binder.**
  - `BoundExpression` is sealed (`BoundExpression.java:30`) and has no subquery variant. `bindOperator` rejects `NOT`, `SUBQUERY` and `PATTERN` (`ExpressionBinder.java:99-117`). `bindAnd` (`:125-140`) is the model for `NOT`. The lambda binder already saves and restores scope (`:812-838`).
  - Native `bindSubqueryExpression` (`bind_subquery_expression.cpp:19-71`): save scope, `bindGraphPattern`, WHERE, `rewriteMatchPattern`, the type, `getUniqueExpressionName(rawName)` (`"_" + id + "_" + name`, `binder.cpp:163-165`), the `COUNT_STAR` aggregate, and a projection (`COUNT_STAR` or `COUNT_STAR > 0`) that takes the subquery's unique name, then restore scope. The visitor's children are the inner node IDs plus the WHERE (`expression_visitor.cpp:148-158`), and a subquery is never constant (`:274`).
  - Native `NOT` (`bind_boolean_expression.cpp:21-43`) casts each operand to `BOOL`, names the result `NOT(child)`, and runs `Not::operation` (`boolean_functions.h:114-118`): null in, null out.
- **Planner.**
  - `JoinType` has all four values. `LogicalOperator.HashJoin` (`:1076-1106`) has `valueConditions` (116 I2) but no mark field. `OperatorSchemas.hashJoin` (`:334-360`) handles no `MARK`. `requireFlatProbeKeys` (`:107-123`) already ports native's rule, including `JoinNodeIDUniquenessAnalyzer`.
  - `PlanValidator.requireSupportedKind` (`:337-343`) rejects `MARK` and `COUNT`. `PlanPrinter` (`:95-96`) prints `join: <TYPE>` for non-inner joins.
  - `OptionalLegs` ports the pull-up analyzer (`:120`) and `getCorrelatedExprs` (`:204-207`). `PlanBuilder` has `filters` (`:237`), `correlatedExpressionsScan` (`:139-141`) and `newlyMatched` (`:218-230`). `CorrelatedScans.outerAccumulate` (`:34-39`) matches only `LEFT`. `Planner.planQueryGraphCollection` (`:595-630`) has the 116 I9 cross-product fallback.
  - Join enumeration (`JoinOrderEnumerator.java:355,454,477,726`) appends filters through `PlanBuilder.filters`.
  - Native `planSubquery` and `planSubqueryIfNecessary` (`plan_subquery.cpp:2084-2169`) run from `appendFilter` (`append_filter.cpp:16`) and `appendProjection` (`append_projection.cpp:12-14`):
    - **uncorrelated:** aggregate (plus a projection for `EXISTS`), then a cross product;
    - **analyzer passes:** `UNNEST_CORRELATED`, keys from the analyzer;
    - **otherwise:** `CORRELATED`, with an accumulate and keys `(e, e)`.
    - `EXISTS` then plans `appendMarkJoin`, with the subquery as the mark (`append_join.cpp:101-118`). `COUNT` plans an aggregate grouped by the build keys, then a `COUNT` join.
  - Native schemas: a mark joins the first probe key's group, and the build side adds nothing (`logical_hash_join.cpp:73-83,127-129`). `COUNT` merges the build columns like `INNER` (`:38-72`). Subquery predicates are placed as soon as their outer variables are matched, because `SubqueryGraph::containAllVariables` ignores names outside the query graph (`query_graph.cpp:15-27`).
- **Optimizer.**
  - `PassSequence` already has every native pass. `HashJoinSipOptimizer` declines non-`INNER`/`LEFT` joins (`:129-131`). `RemoveUnnecessaryJoinOptimizer` requires `INNER`. Filter push-down treats a hash join as a barrier (`:154`).
  - `CountRelTableOptimizer` ports the basic rewrite only. Its Javadoc lists the anti-edge chain as a placeholder sub-rule.
  - Native, for `MARK` and `COUNT`:
    - never removed (`remove_unnecessary_join_optimizer.cpp:31-43,108-117`);
    - projection push-down skips a mark join (`projection_push_down_optimizer.cpp:115-117`);
    - build-to-probe SIP is `INNER` only, while probe-to-build SIP has no type check (`acc_hash_join_optimizer.cpp:403-482`);
    - limit and group-key push-down stop at them.
  - The fork's anti-edge rewrite (`count_rel_table_optimizer.cpp:120-621`) turns exactly one mark join plus a `NOT(mark)` filter, over a triangle with internal-ID `<>` filters and at least four extends, into `CountAntiEdgeChain`. That is LSQB q9's shape. q8's `TagId <>` is not an internal ID, so q8 does not match.
- **Processor.**
  - `PhysicalMapper.rejectHashJoin` (`:178-215`) rejects non-`INNER`/`LEFT` joins and value keys. `HashJoinBuild.createSharedState` (`:133-145`) builds internal-ID keys only. `HashJoinProbe.FlatKeyState` (`:593+`) tracks `tupleOpen`/`tupleMatched` for the left mode; `UnflatKeyState` probes in place.
  - Native `getMarkJoinResult` (`hash_join_probe.cpp:148-162`) writes a raw `bool`, never null: per flat tuple, or for every selected position of an unflat group. `getCountJoinResult` (`:137-146`) writes `0` on a miss. A null flat key and an empty table both give no match (`join_hash_table.cpp:30-42,175-185`).
  - From the code, not a test: an unflat mark probe calls `discardNull` (`value_vector.cpp:66-87`), which drops null-key positions from the shared selection instead of marking them false (P1).
- **Fixtures.** `--database graph-values-db` has `KNOWS` only from `i % 7 == 0` to `i+1` and `i+3`, so no two-hop `KNOWS` chain exists. `TAGGED` has 6 edges. LSQB q8 and q9 have no capture.

## Goals / Non-Goals

**Goals:**
- `EXISTS`, `COUNT` and pattern expressions with native parsing, binding, names and scope.
- Native unnested and correlated subquery plans with mark and count joins, in `WHERE`, `WITH ... WHERE` and projections, nested.
- Mark and count probes on the shared hash table; three-valued `NOT` on every tier.
- LSQB q8- and q9-shaped queries execute and agree with native.

**Non-Goals:** the proposal's list. Also excluded:
- value-keyed joins (maintainer decision 2026-11-09);
- the cross-product operator (change 146);
- the anti-edge count rewrite (P2);
- subquery join hints;
- new kernels beyond `NOT`, and benchmark gates.

## Decisions

### D1. Parser

- A new `ParsedSubqueryExpression` record holds the subquery type (a new `SubqueryType` enum with native codes), pattern elements, optional WHERE, span and raw name. Its expression type is `SUBQUERY`.
- `transformAtom` builds it for `oC_ExistCountSubquery`. For `oC_PathPatterns` it builds an `EXISTS` subquery holding the single pattern element.
- A hint inside the braces is rejected with the existing join-hint code and the hint's span. Native accepts hints, and Ladybug4j rejects them everywhere.
- The raw name is the context's text, as native `ctx.getText()` produces it. The exact text, including whitespace, is pinned by the binder corpus's column names.
- `SUBQUERY` and `PATTERN_EXPRESSION` are removed and codes 90 and 91 retired. `ParserContractsTest` counts 42 and checks that both codes stay unused.
- The two corpus rejections become accepted entries: exists, count, nested, negated and plain pattern expressions, a multi-part pattern, a pattern expression with an anonymous end node, and a hinted subquery (rejected).
- Expression visitors that walk parsed children treat the subquery as native's visitor does: patterns and WHERE, never the WHERE as an ordinary child.

Alternative: rewrite pattern expressions in the binder. Rejected: native rewrites them in the transformer, so the parsed AST would differ.

### D2. Binder

- **Subquery expression.** A new sealed `BoundExpression.SubqueryExpression` record holds the subquery type, the bound query graph collection, the predicate, the `COUNT_STAR` aggregate, the projection expression, the unique name, the raw name and the `BOOL`/`INT64` type. It is non-nullable.
  - Binding is native's: save scope, `bindGraphPattern`, WHERE, the self-loop and inline-property rewrites into the predicate, then restore.
  - Unique names are consumed in native order (subquery, `COUNT_STAR`, then literal `0` for `EXISTS`). The projection takes the subquery's unique name.
  - Every exhaustive switch over `BoundExpression` gains the variant. Children, dependent variables and constant checks follow native's visitor. A subquery is never folded.
  - Label pruning and republishing visit the subquery's graph, as for a match clause.
- **Nested subqueries** bind inside the inner scope, so they see the enclosing subquery's variables.
- **`NOT`** binds through a `NOT` operator overload (`PROPAGATE` null rule), with `AND`'s implicit cast to `BOOL`, the unique name `NOT(child)`, and nullability from its operand.
- **Exclusions** (P4), checked after children bind:
  - a recursive relationship or named path in the subquery fails with `LBJ-binder-unsupported-patterns`;
  - a subquery in an `OPTIONAL_MATCH` WHERE, in a lambda or quantifier body, or in an `ORDER BY` key that is not a projected column fails with `LBJ-binder-unsupported-expressions`.
  - The binder knows each position when it binds the expression, through a position flag in the expression binder that is set by the clause binders.
- **Existence rewrite.** `ExistenceRewriter.nonNull` reads `nullable()`, so a subquery counts as non-null without a special case.

### D3. NOT kernel

- `NOT(BOOL) -> BOOL` gets one per-value definition under the change 105 contract: a `ScalarImplementation.NOT` entry, a `FunctionRegistry` operator descriptor, and a `KernelDescriptors` entry with a `PROPAGATE` null rule.
- The build-time generated interpreter and fused stages come from the same emitter. The generated-stage coverage rule then covers `NOT` with no hand-written second path.
- Bind-time folding of `NOT` over literals goes through the existing constant evaluator. The optimizer's `BoolFolding` already specifies `NOT`; its port is checked against the now-reachable plans.
- Storage predicate push-down gets no `NOT` form: native pushes none.
- No decision record is needed: this is a plain scalar definition, not a Vector API or multi-flavor kernel.

### D4. Planner

- **Model.**
  - `LogicalOperator.HashJoin` gains a nullable `mark` field (a `SubqueryExpression`), required exactly for `MARK`.
  - `OperatorSchemas.hashJoin` adds native's `MARK` schema: the probe schema plus the mark in the first probe key's group, and all key groups flat when there are several. `COUNT` merges the build columns like `INNER`. `requireFlatProbeKeys` is already native.
  - Factorization: the probe and build flatten rules apply to `MARK` and `COUNT` as native's `appendMarkJoin` and `appendHashJoin` do.
- **`planSubqueryIfNecessary`.** `PlanBuilder.filters` and `Planner`'s projection append call one helper that collects subquery expressions not yet in scope and plans each over the current plan. This covers join enumeration, which appends filters through `PlanBuilder.filters`, as native does.
  - `newlyMatched` and `variables` take only the variables bound outside the subquery, as `containAllVariables` ignores names outside the query graph.
  - A subquery's plan is deterministic for a given outer plan, so every enumerated candidate gets an equivalent subplan.
- **`planSubquery`.** The correlated expressions are `getDependentExprs` over the outer schema: outer-scope node IDs and outer expressions in the predicate. Then:
  - **Uncorrelated:** plan the subquery in a new context with its predicates. Append `Aggregate({}, {COUNT_STAR})`, plus `Projection(COUNT_STAR > 0)` for `EXISTS`, then a `REGULAR` cross product. Mapping keeps the change 146 placeholder (P3).
  - **Unnested:** `OptionalLegs`' pull-up analyzer is shared, not copied. The subquery is planned in a new context with `UNNEST_CORRELATED` ID-only scans and keyed on the analyzer's join conditions. Its graphs keep the reference join order (I9). An `EQUALS` with an inner property gives a value condition, which fails at mapping.
  - **Correlated:** `Accumulate(REGULAR)` of the correlated expressions over the outer plan. The build side starts from `PlanBuilder.correlatedExpressionsScan`. Keys are `(e, e)`, and an outer property key is a value condition.
  - **`EXISTS`:** a `MARK` join whose mark is the subquery. Its SIP prohibition follows native `appendHashJoin`.
  - **`COUNT`:** `Aggregate(build keys, {COUNT_STAR named as the subquery})` on the build side, then a `COUNT` join.
  - The 116 cross-product fallback for an expressions scan with no host query graph applies unchanged.
- **Scope.** After the join, the subquery expression is in scope as a column, so filters, projections and aggregates read it like any other column. Its unique name equals the projection's, as in native.
- **Validation.**
  - `PlanValidator` accepts `MARK` and `COUNT`.
  - The planner-output checkpoint accepts `REGULAR` accumulates and expressions scans under correlated mark and count joins, as for left joins.
  - The uncorrelated subquery's cross product is planner output, as the optional one was.
- **EXPLAIN.** The `join: MARK` and `join: COUNT` lines exist already. The mark expression prints in native's form, read from a native `EXPLAIN` capture. Inner plans are unchanged.

Single-part, WITH and optional plans, every benchmark golden and every reference plan must stay byte-identical.

### D5. Optimizer

- **Solver.** `CorrelatedScans.outerAccumulate` matches any join type whose probe child, below flattens, is an accumulate, so the solver links mark and count legs. `PlanValidator.isSolvedCorrelatedLeg` follows.
- **SIP.** `HashJoinSipOptimizer` keeps build-to-probe for `INNER` only and gives native probe-to-build SIP to `INNER`, `LEFT`, `MARK` and `COUNT`. The limit variant stays `INNER` only, and correlated legs are skipped. The 115 position barrier stays.
- **Removal, null awareness.** `RemoveUnnecessaryJoinOptimizer` keeps requiring `INNER`. `canBeNull` gains nothing, since mark and count columns are never null.
- **Projection push-down** projects no payload of a mark join's build side, still pruning inside it as native does, and treats `COUNT` like `INNER`. It keeps the aggregate's group keys, which are the join's build keys.
- **Limit, group-key push-down** already stop at non-`INNER` (limit) and non-`INNER`/`LEFT` (group-key) joins; tests pin them for `MARK` and `COUNT`.
- **Filter push-down** keeps a predicate over the mark or count above the join: the hash join is a barrier, and the column exists only above it.
- **CountRelTable anti-edge chain** stays a placeholder sub-rule (P2). Its decline trace names it for the q9 shape.
- **Existence rewrite.** An uncorrelated `EXISTS` plans a keyless `COUNT_STAR` consumed as `> 0`, which `ExistenceRewriter` may cap with `LIMIT 1`. That is correct, but the plan fails at mapping (P3).
- **Audit,** as in 115 and 116. Every prefix of the native sequence, completed by factorization, returns the unoptimized plan's interpreter result. The plans are unnested, correlated, nested, negated, count, projected, a subquery over an optional variable, and the q8 and q9 shapes, over seeded graphs with and without statistics. A defect becomes an I-note and a fix.
- **Reference interpreter.** `LogicalPlanInterpreter` gains mark and count joins.

### D6. Processor

- **Mapping.** `rejectHashJoin` accepts `MARK` and `COUNT` on internal-ID keys and still rejects value conditions with `LBJ-processor-hash-join`. A count join with an unflat probe key, or a mark join unflat where `requireFlatProbeKeys` says flat, is a `PlannerInvariantException`.
- **Build.** A mark build carries no payload. A count build's payload is the aggregate's count column. The table is the shared `HashTable` with internal-ID keys and `NullKeys.SKIP`, as for inner and left joins.
- **Mark probe.**
  - Flat mode extends `FlatKeyState` with a mark mode chosen at mapping. Each probe tuple emits once, with mark `tupleMatched` and no build gather. A null key or an empty table gives false.
  - Unflat mode extends `UnflatKeyState` for a unique build key. It writes the mark for every selected position in the key group's `BOOL` vector, with no selection change.
  - A null key gets false instead of native's `discardNull` row drop (P1).
- **Count probe.** Flat only. Each probe tuple emits once with the count gathered from its single match, or `0`. A null key or empty table gives `0`.
- **Output vectors.** The mark is a non-nullable `BOOL` vector in the first key's group. The count is an `INT64` that is never null; it keeps the aggregate's nullable layout with every valid bit set (I7). Both are worker-local and reused per batch.
- **Pipelines.** A correlated subquery reuses 116's collector/expressions-scan ownership and build-depends-on-probe order. The count aggregate is an ordinary `HashAggregate` sink feeding the count build.
- **Expressions.** A subquery expression maps to a column read by unique name once it is in scope. Evaluating one that is not in scope is a planner invariant error.
- **Allocation.** The flat and unflat mark probes and the count probe get `ThreadMXBean` steady-state tests, like the left probe's.

### D7. Evidence

- **Parser and binder corpora.** Parser entries as D1 lists. Binder entries:
  - bound: exists, count, pattern expression, negated, nested, projected with and without an alias, an inner variable reused in a nested subquery, `NOT` over a comparison and over a column;
  - errors: an inner variable used after the subquery, an unknown variable inside, `NOT` over a non-Boolean;
  - unsupported: each exclusion.

  Regenerate them with the parser fixture generator and `tools/generate-binder-fixtures.py` (released `liblbug`).
- **Expression fixture.** Add `NOT` values (true, false, null) to the native expression fixture, if that fixture captures per-function values. Otherwise a hand-checked unit test covers the truth table.
- **Captures.** Extend `--database graph-values-db`:
  - exists and count in WHERE and in projections;
  - an unnested and a correlated subquery (property-correlated captures are kept as expected-failure checks in Java only);
  - nested, empty, negated and plain pattern expressions;
  - a subquery over a node an optional match null-extended;
  - q8- and q9-shaped queries (P5).

  Record native `EXPLAIN` for each planner scenario, to confirm the strategy, with the native facts this change relies on, in `fixtures/native-v49/provenance/subquery-native-facts.md`. `GraphValueCompatibilityTest` and the Python `test_graph_values.py` compare them as multisets.
- **Unit tests.** In-memory sources with hand-derived expectations, plan tests per planner scenario, 1 and 3 workers, interpreted, eager and adaptive.

LSQB q8 and q9 themselves run on the maintainer's AWS matrix. No performance claim and no new Vector API kernel, so no gate or decision record.

## Risks / Trade-offs

- [Planning a subquery inside join enumeration multiplies planner work by the number of candidate plans] → native does the same. The subquery plan depends only on the outer schema and cardinality, so the planning-time budget tests stay as they are, and every benchmark plan is unchanged because none contains a subquery.
- [Unique-name counters drift from native, which changes column names] → the binder corpus pins column names, and counters are consumed in native order.
- [The unflat mark probe writes a mark into a group whose selection other operators share] → the mark vector belongs to the join's output schema. The selection is never modified, and differential tests run flat and unflat probes against the reference.
- [`NOT` changes filter shapes that storage push-down or zone-map hints inspect] → none of them accept `NOT`. Every pushed-predicate test and golden must stay unchanged.
- [Excluded subquery positions are common in real queries] → each fails deterministically before side effects. P4 lists them.
- **Plan findings for the gate:**
  - **P1:** native's unflat mark probe appears to drop null-key positions instead of marking them false (`discardNull`, read from the code; no native test covers it). The spec gives false, which matches native's flat path. The capture "Null correlated node" checks native. If native drops rows on a reachable query, this is a native defect, handled as 115 I10 was, and the maintainer decides. Alternative: force flat probe keys for every mark join, which avoids the question but diverges from native factorization.
  - **P2:** native plans LSQB q9 with the fork-only `CountAntiEdgeChain` operator. Ladybug4j keeps the mark-join plan, so q9's `EXPLAIN` differs while its result does not. No change in the order table owns the anti-edge rewrite. Recommendation: leave it as a placeholder sub-rule until a measured q9 gap asks for it.
  - **P3:** an uncorrelated subquery plans a `REGULAR` cross product and fails at mapping with `LBJ-processor-cross-product` until change 146. That keeps 116's P3 position.
  - **P4:** a subquery in an optional-match WHERE, in a lambda or quantifier, or in an unprojected `ORDER BY` key fails while binding. Native has no rejection of its own for them; whether it plans them correctly was not checked. Each would need its own correlated-leg or ordering analysis, which this change does not specify.
  - **P5:** the graph-values fixture has no two-hop `KNOWS` chains, so the q8 and q9 shapes need data. Proposal: add one relationship table, `FOLLOWS(P→P)`, over a few dozen persons with triangles, some reverse edges, and `TAGGED`-style tags from existing data. Every existing capture must keep byte-identical rows. If an unlabeled-relationship capture changes, the new edges move to a separate small node pair instead, recorded as an I-note.

- **Gate decisions (maintainer, 2026-11-09):** all five findings accepted as written.
  - P1: an unflat mark probe writes false for a null key. The "Null correlated node" capture checks native; a native row drop on a reachable query is a native defect, handled as 115 I10 was.
  - P2: the anti-edge chain stays a placeholder sub-rule.
  - P3: an uncorrelated subquery keeps the cross-product placeholder at mapping.
  - P4: the excluded positions fail while binding.
  - P5: the fixture gains `FOLLOWS(Person→Person)` as proposed, with the stated fallback to a separate node pair.

## Open Questions

- The exact native `EXPLAIN` text of a mark join's mark expression is read from the capture in task 3.4. It changes only printer strings.

## Implementation notes

- **I1.** Gate decisions of 2026-11-09: P1–P5 accepted as written (see "Gate decisions" above).
- **I2.** Parser and `NOT` (tasks 1.1, 2.1).
  - Native `liblbug` accepts every D1 corpus shape, including a join hint inside a subquery, and rejects the short form without `MATCH` as a syntax error.
  - `NOT` is one `BooleanDefinitions.not` definition, used by the scalar folder, the build-time generated kernels and fused stages. The native expression fixture now records `NOT` over the nine `V.b` rows (`not` records, facts `not-null-or-negation` and `not-null-result`).
  - The registry version is now `…-change117`, so the 30 binding goldens change only in their `registry` line.
- **I3.** Binder model (task 2.2).
  - The `EXISTS` projection `COUNT_STAR() > 0` carries the subquery's unique name, as native `setUniqueName` gives it. `ScalarFunctionExpression` therefore gained an optional fixed unique name; every other function keeps its structural name.
  - For `COUNT`, native renames the shared `COUNT_STAR` object, so the aggregate itself carries the subquery's name. The counter is still consumed for `COUNT_STAR` first.
  - Subquery graphs are kept mutable in `BindingState.subqueryGraphs` and re-snapshotted when patterns are republished. A reused outer node therefore carries the labels its own match clause pruned.
  - Label pruning does not visit nodes that exist only inside a subquery: native `MatchClausePatternLabelRewriter` visits match clauses only. D2's sentence "Label pruning and republishing visit the subquery's graph" is read as republishing. Maintainer confirmed this reading on 2026-11-09.
- **I4.** Native disagreements found by the binder corpus (task 2.4). Maintainer decision of 2026-11-09: native's empty-alias collision is a native defect and is not ported.
  - **Subquery in an `ORDER BY` key.**
    - The delta scenario query `MATCH (a:Person) RETURN a.ID ORDER BY COUNT { MATCH (a)-[:knows]->(b:Person) }` fails natively with `Binder exception: a.ID has data type INT64 but REL was expected.`
    - Cause: without aggregation, native `bindProjectionBody` adds every `RETURN` item to the scope under its alias (`bind_projection_clause.cpp:337`), and an unaliased item's alias is empty. Native `bindQueryRel` (`bind_graph_pattern.cpp:215-224`) then looks up the anonymous relationship's empty name and finds `a.ID`. `bindQueryNode` does the same for an anonymous node.
    - Ladybug4j skips the scope lookup for an empty name (`GraphPatternBinder.java:101,211`), so it reports `LBJ-binder-unsupported-expressions` instead.
    - Resolution: the delta keeps the scenario and adds "Empty alias is not a pattern variable". The corpus entry `subquery-in-order-by` uses an aliased projection, which native binds and Ladybug4j rejects. The unaliased query is pinned by `SubqueryBindingTest`, and task 5.4 records the native fact in `subquery-native-facts.md`.
  - **Subquery in a lambda or quantifier body.** Native fails with an internal assertion (`parsed_subquery_expression.h:44`, `UNREACHABLE_CODE` from `ParsedSubqueryExpression::copy`), not with a diagnostic. Ladybug4j's `LBJ-binder-unsupported-expressions` is a deterministic replacement. These cases are covered by unit tests only, because the binder corpus has no intent for a native assertion.
- **I5.** Planner (tasks 3.1–3.4).
  - `Subqueries.planIfNecessary` runs from `PlanBuilder.filters` and from `Planner.projection`. Only top-level subqueries are collected: natively a subquery has no expression children, so the collector does not descend into its WHERE.
  - The pull-up analysis is `OptionalLegs.pullUp`, shared with optional legs.
  - A subquery's graphs get their reference plans through `Planner.planSubqueryGraphs`. Its properties come from the subquery alone (`PropertyCollector.collect(SubqueryExpression)`), as native `PropertyExprCollector::visitSubqueryExpr` collects them: relationship IDs, then the WHERE. The same rule now drives `WithProjectionRewriter`.
  - Subquery predicates are assigned to a query graph only when every variable they read is in it, as native `canProjectExpression` assigns them. So a pattern expression over outer nodes only, such as q8's, is placed during join enumeration, and any other subquery is filtered after the graphs.
  - Native `appendMarkJoin` sets no SIP prohibition, and `appendHashJoin` of a `COUNT` join does. Ladybug4j plans without statistics, so neither join carries a prohibition at planning. D4's "Its SIP prohibition follows native appendHashJoin" is read as the count join's.
  - Estimation: while planning, a mark join keeps the probe cardinality and costs `computeHashJoinCost` with no output; `CardinalityUpdater` estimates it as any hash join.
  - Validation: `Subqueries.isSubqueryJoin` recognizes a mark or count join, or the cross product of an uncorrelated subquery. Its build side below flattens and filters is the keyless aggregate, its `EXISTS` projection, or the `COUNT_REL_TABLE` that rewrite produces. The statement-level walks (coverage, conjuncts, bound nodes, primary-key scans, empty results) visit only its probe side, plus the filters that push-down moved above the subquery's plan in its build side.
  - Native `EXPLAIN LOGICAL` (released `lbug_cli` v0.22.1, empty benchmark schema) agrees with these plans in strategy, keys and operator order: negated pattern (unnested mark join on `a._ID`, `b._ID`), projected count (count join over an aggregate keyed on `a._ID`), nested exists (inner mark join in the outer build), property-correlated exists (accumulate probe, distinct expressions-scan build).
  - Native prints neither the join type nor the mark. Ladybug4j's `join:` and `mark:` lines are its own; the mark prints as the subquery's raw text.
  - Native also plans `SUM(COUNT { … })`'s subquery a second time for the projection above the aggregate, where it is out of scope: an uncorrelated cross product, which native's `CountRelTableOptimizer` turns into `COUNT_REL_TABLE`. Ladybug4j does the same, so that query fails at mapping with the cross-product placeholder (P3).
  - Native keeps an uncorrelated `EXISTS` filter above its cross product and pushes a copy into the build side. Ladybug4j's filter push-down only moves it into the build side. This is checked in the optimizer audit (task 4.3).
- **I6.** Optimizer (tasks 4.1–4.3).
  - `CorrelatedScans.outerAccumulate` matches a hash join of any type over an accumulate, as native `isAccHashJoin` does, so the solver and the links cover mark and count legs. The planner-output checkpoint still admits a `REGULAR` accumulate only under a left, mark or count join.
  - `HashJoinSipOptimizer` gives probe-to-build SIP to every join type and build-to-probe to inner joins only. It skips every correlated leg; inner joins inside a correlated build side keep their own SIP.
  - `ProjectionPushDownOptimizer` projects no payload of a mark join's build side.
  - `CountRelTableOptimizer` names the anti-edge chain in its decline trace when the count is over exactly one mark join under a `NOT` of its mark.
  - The limit, group-key, filter push-down and redundant-join passes already stopped at non-inner joins.
  - Audit "Every pass preserves subquery results" (`SubqueryOptimizerTest`): 16 subquery plans, among them the q8 and q9 shapes, through every prefix of the native sequence completed by factorization, and with statistics, over 4 seeded graphs each. Every result equals the unoptimized plan's; no pass defect was found.
  - Filter push-down moves an uncorrelated subquery's predicate into its cross product's build side, as native `visitCrossProductReplace` pushes a predicate only the build side evaluates. Native's `EXPLAIN` also shows a filter above that cross product; the plan fails at mapping either way (P3).
  - The "1 and 3 workers" half of "Mark and count joins with a small probe side" runs end to end in task 5.3.
- **I7.** Processor (tasks 5.1–5.3).
  - `HashJoinProbe.Mode` replaces the left-join flag.
    - A mark join installs a non-nullable `BOOL` mark in the first key's chunk and maps no build payload, as native `getExpressionsToMaterialize` gives none.
    - Its flat probe stops the chain walk at the first match. Its unflat probe, over a unique build key, marks every selected position and leaves the selection as it is; a null key is false (P1).
    - A count join is the left join's flat walk, writing `0`, and a valid bit, for an unmatched tuple. Its count column keeps the aggregate's nullable layout, so the bit matters.
  - `MarkCountHashJoinTest` covers the probe semantics over both table variants, 1 and 3 workers, and one and the default partition count. `HashJoinTest.markAndCountProbeAllocationBudget` measures the flat and unflat mark and the count probe.
  - The two-key "Partial key match" runs end to end in `SubqueryQueriesTest.negatedPatternExpression`.
  - A defect the end-to-end tests found: `FactorizedTableScan`'s one-row-per-batch form never declared the window of its single-state chunks' columns, whose chunk it does not reset. So an accumulate with a single-state group read zero rows there. A correlated count subquery whose build side gets probe-to-build SIP on an inner join scans such an accumulate. The scan now resets those columns to one row per batch.
  - A correlated subquery is mappable when its correlated expressions are node IDs only, as with `WHERE id(c) <> id(a)`. Property correlation fails at mapping (maintainer decision), and so does an uncorrelated subquery (P3); both fail before any side effect.
- **I8.** Evidence and support claims (tasks 5.4, 6.1).
  - `graph-values-db` gains `FOLLOWS(P→P)` after `RATED` (P5, no fallback needed). Every earlier `*.expected.json` and `*.txt` capture is byte-identical after the rebuild; the `*.raw.txt` files differ only in the shell's timing lines.
  - There are 13 `subquery-*` captures. 12 equal Ladybug4j's rows as multisets with 1 and 3 workers, in Java (`GraphValueCompatibilityTest`) and in Python (`test_graph_values.py`). `subquery-property-correlated` returns native rows, and Ladybug4j fails it at mapping with `LBJ-processor-hash-join`. In Python, that diagnostic is a plain `Ladybug4jError`, because the hash-join entry is `PARTIAL`.
  - P1 answer: in both reachable shapes tried, native flattens the mark probe's key, and a null-extended correlated node reads `False` and `0`. The unflat `discardNull` path was not reached. See `subquery-native-facts.md`.
  - Support claims were regenerated with `make support-matrix build-manifest`. They cover the parser (`ParsedSubqueryExpression`, `SubqueryType`, and the `Parser` scope), the binder `Binder` scope, `NOT` in the function, kernel, evaluator and stage-IR entries, the planner's join types, `Planner`, `JoinCondition` and `CorrelatedScans`, the optimizer passes `CorrelatedSubqueryUnnestSolver`, `HashJoinSIPOptimizer`, `RemoveUnnecessaryJoinOptimizer`, `ProjectionPushDownOptimizer` and `CountRelTableOptimizer`, and the processor's `HashJoin`. `docs/not-for-humans/architecture-map.md` follows.
  - `CsrFixtureManifestTest` pins `FOLLOWS` after `RATED`.
  - Gates of 2026-11-09: `checkFormat` and `check` pass. The first `check` run failed in the load-sensitive compile-timing test `CodegenModesTest.aCompileFinishingAfterTheQueryServesTheNextExecution`; it passed alone and in the rerun of the whole gate. `pythonTest`: 722 tests pass, 1 skipped.
- **I9.** Verification fixes of 2026-11-09 (`/openspec-verify-change`).
  - **No cardinality cap on unnested subqueries.** Native caps a correlated node's estimated cardinality at the outer plan's only to choose the subquery's join order. Ladybug4j's planner is statistics-free, and `JoinOrderStep` re-plans match clauses only, so a subquery's graphs keep the reference join order and a cap would change nothing. The planner delta "Unnested subquery" says so instead of requiring the cap. Statistics-driven join order inside a subquery is a follow-up that no change in the order table owns; results do not depend on it.
  - **Delta wording.** The optimizer delta now says that projection push-down projects no payload of a mark build side (I6). "Nested subquery sees the enclosing subquery" uses the corpus query, whose inner predicate reads `a`. "Subquery predicate in a match" says the probe binds `a._ID` and `b._ID`, since `b` comes from an extend. "Subquery queries agree with native" and "Captured subquery queries" carve out the property-correlated capture, which fails at mapping.
  - **`FactorizedTableScan` null row.** The one-row-per-batch form's row of nulls now declares the one-row window of single-state columns, as I7 did for copied rows; before, such a column read zero rows (`PipelineRuntimeTest.theNullRowOfAnEmptyAccumulateCoversItsSingleStateColumn`).
  - **Mark joins get no planner prohibition.** `PlannerSipProhibitions` skips mark joins, as native `appendMarkJoin` sets none (I5). Before, a mark join whose probe exceeded `SIP_RATIO` times its build was `PROHIBIT_PROBE_TO_BUILD`; this had no effect on SIP, which needs a smaller probe anyway (`SubqueryQueriesTest.markJoinGetsNoPlannerProhibition`).
  - **Tests added.** Limit push-down stops at a count join; group-key push-down stops directly above a mark or count join; the small-probe SIP results equal the plan without SIP; the audit runs every prefix with statistics too; the predicate-over-the-mark check is no longer vacuous. Mapping asserts the mark probe and its payload-free build; unflat count and mark probe keys are planner invariant violations; the stale `D3_TABLE` entries now say `implemented`. Evaluation errors fail cleanly in the outer accumulate's pipeline and in the probe pipeline as well as in the build side, and the baseline also checks reservations. The in-memory source has no outstanding-snapshot counter to compare after a run; snapshot side effects stay covered by the rejection tests, as in change 116.
  - Kept as they are: the parser corpus pins acceptance and column names for every `parsed` entry, not ASTs, so subquery shapes stay pinned by `SubqueryTransformTest`.
