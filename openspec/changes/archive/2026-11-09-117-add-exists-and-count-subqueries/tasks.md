# Tasks

## 1. Parser

- [x] 1.1 Implement D1: `SubqueryType` with native codes, `ParsedSubqueryExpression`, and `transformAtom` for `oC_ExistCountSubquery` and `oC_PathPatterns`. Make a hint inside a subquery fail with the join-hint code. Remove `UnsupportedSyntax.SUBQUERY` and `PATTERN_EXPRESSION`, retiring codes 90 and 91, and update parsed-expression visitors. Update `ParserContractsTest` (42 entries, codes 90 and 91 unused) and `UnsupportedSyntaxTest`. Replace the two corpus rejections with D1's accepted entries, and regenerate `expected.json` with the parser fixture generator. Verify the parser-delta scenarios "Exists subquery in a WHERE", "Count subquery in a projection", "Several pattern parts", "Nested subquery", "Short form is a syntax error", "Join hint inside a subquery", "Negated pattern expression", "Plain pattern expression", "Retired codes", "Corpus pins accepted shapes" and "Unsupported expression" with `./gradlew :parser:test`.

## 2. Binder and NOT

- [x] 2.1 Implement D3's `NOT` definition, descriptor and registry entry, and D2's `NOT` binding. Remove `NOT` from the binder's unsupported operators. Test "NOT binds as native does", "NOT over a non-Boolean operand", "Unsupported operator", "NOT truth table", "NOT as a filter" and "NOT on every tier" (interpreted, eager and adaptive; all, indexed and bitmask selections; flat, unflat and sliced inputs; row reference evaluator differential). Run the kernel-emitter generated-source checks and confirm every pushed-predicate test and golden is unchanged.
- [x] 2.2 Implement D2's `SubqueryExpression` variant: native binding order, scope save and restore, nested scopes, native unique-name order, the `COUNT_STAR` projection, and native visitor children, dependent variables and constant rules. Extend every exhaustive switch over `BoundExpression`. Test "Exists subquery", "Count subquery", "Pattern expression", "Unknown variable inside a subquery", "Inner variable does not leak", "Nested subquery sees the enclosing subquery", "Subqueries are non-null", "Hand-built subquery" and "Parsed rejections unchanged" over in-memory catalogs. Confirm the 30 binding goldens are unchanged.
- [x] 2.3 Implement D2's exclusions after children bind. Test "Recursive relationship inside a subquery", "Subquery in an optional WHERE" and "Subquery in an ORDER BY key", including the projected-alias case that binds, plus a lambda-body case.
- [x] 2.4 Extend the binder corpus with D7's entries and regenerate it with `python3 tools/generate-binder-fixtures.py` (released `liblbug`). Add any new native template to `BinderOracleCorpusTest.TEMPLATES`. Verify with `BinderOracleCorpusTest` that every message, span, column name and type matches, including "Native column name". If native differs from the binder delta, record an I-note and stop for the maintainer before continuing.

## 3. Planner

- [x] 3.1 Add the `mark` field to `LogicalOperator.HashJoin` and native's `MARK` and `COUNT` schemas and flatten rules in `OperatorSchemas`. Make `PlanValidator` accept `MARK` and `COUNT`, and accept accumulates and expressions scans under correlated mark and count joins at the planner-output checkpoint. Test "Mark join is printable and valid", "Non-inner join is printable but unsupported", "Mark expression only on a mark join", "Mark schema", "Two keys need flat probe keys", "Subquery accumulates are planner output" and "Optional match accumulates are planner output". Update `PlanValidatorTest` and `UnsupportedPlansTest` where they used mark joins as unsupported stand-ins.
- [x] 3.2 Port `planSubqueryIfNecessary` and `planSubquery` (D4). Hook them into `PlanBuilder.filters` and the projection append, and restrict `newlyMatched` to outer variables. Plan the uncorrelated, unnested and correlated strategies, sharing `OptionalLegs`' analyzer and `correlatedExpressionsScan`. Plan `EXISTS` as a mark join, and `COUNT` as an aggregate plus a count join. Test "Subqueries are planned", "Subquery predicate in a match", "Subquery in a projection", "Subquery inside an aggregate", "Shared nodes", "Outer property", "Uncorrelated subquery", "Node-correlated subquery unnests", "Non-equality outer property is correlated", "Unnested mark join", "Expressions-scan build side", "Count join shape" and "Nested exists" from parsed queries, with and without statistics.
- [x] 3.3 Remove "subqueries" from `UnsupportedPlans` and its Javadoc, and update the planner support entries (`join-type`, `unsupported-plans`, `planner`) and `ProposalPlaceholderAuditTest`. Confirm that every logical-plan golden, reference plan, WITH plan and optional plan test is unchanged ("Placeholder audit").
- [x] 3.4 Capture native `EXPLAIN` for each planner scenario with the released `liblbug`, and check that the strategy, keys and operator order agree. Make `PlanPrinter` print the mark in native's form. Record any disagreement as an I-note before continuing.

## 4. Optimizer

- [x] 4.1 Extend `CorrelatedScans.outerAccumulate` and `PlanValidator.isSolvedCorrelatedLeg` to every join type (D5). Test "Correlated subqueries are linked", "Nested correlated subqueries", "Correlated optional leg is linked", "Chained correlated legs" and "Unlinked expressions scan".
- [x] 4.2 Apply D5's `MARK`/`COUNT` rules:
  - SIP: native probe-to-build for mark and count joins, build-to-probe for `INNER` only;
  - projection push-down: nothing pruned on a mark build;
  - limit, group-key and filter push-down: barriers;
  - the anti-edge chain decline trace.

  Test "Mark join with a filtered build side", "Mark and count joins with a small probe side", "Correlated leg keeps the solver's SIP", "Mark join kept", "Limit stops at a mark join", "Predicate over the mark stays above" and "Anti-edge chain stays a mark join". Update `RewritePassesTest`, `SemiMaskTest` and the 116 placeholder audit, which used mark and count joins as unsupported stand-ins.
- [x] 4.3 Add mark and count joins to `LogicalPlanInterpreter`. Run D5's audit, "Every pass preserves subquery results": every prefix of the native sequence, completed by factorization, over the subquery plans D5 lists, on seeded graphs with and without statistics. Fix each defect in its pass and record it as an I-note.

## 5. Execution

- [x] 5.1 Implement D6's mapping, mark build and flat mark and count probes in `HashJoinProbe`, with non-nullable `BOOL` and `INT64` outputs. Test "Mark and count joins map", "Non-inner join rejected", "Non-ID key rejected", "Matched and unmatched probe tuples", "Empty build side of a mark join", "Null probe key on a mark join" (flat), "Partial key match on a mark join", "Counted and uncounted probe tuples", "Empty build side of a count join" and "Null probe key on a count join". Use both table variants, one and the default partition count, and 1 and 3 workers.
- [x] 5.2 Implement the unflat mark probe over a unique build key (D6), writing false for null keys (P1). Test "Unflat mark probe", "Null probe key on a mark join" (unflat) and "Mark probe tiers agree". Add the "Mark and count probe allocation budget" `ThreadMXBean` tests for the flat, unflat and count probes.
- [x] 5.3 Map subquery expressions as column reads by unique name, and run subquery queries end to end. Test "Subquery queries execute", "Empty subquery", "Negated pattern expression", "Correlated leg pipeline order", "Property-correlated subquery", "Uncorrelated subquery" and "Cancel in a correlated subquery", plus memory denial and an evaluation error with counters at baseline. Use in-memory sources, interpreted, eager and adaptive execution, and 1 and 3 workers.
- [x] 5.4 Resolve P5. Then extend `--database graph-values-db` in `tools/generate-csr-scan-fixtures.py` with D7's captures, generated by the released `v0.22.1` `lbug`/`liblbug`. Record the asset URL, SHA-256, commands and capture hashes in `csr-scan-manifest.json` and `queries.json`, and recompare the existing captures, which must keep byte-identical rows. Write `fixtures/native-v49/provenance/subquery-native-facts.md`, including native's answer to P1. Compare every capture as a multiset in `GraphValueCompatibilityTest` and the Python `test_graph_values.py` ("Captured subquery queries", "Null correlated node"). Verify with `--check`, `tools/verify-provenance.py` and the manifest hash tests. If native disagrees with a delta, record an I-note and stop for the maintainer.

## 6. Support claims and integration

- [x] 6.1 Update the support scopes listed in the proposal's support-matrix delta and `docs/not-for-humans/architecture-map.md` (as `ArchitectureMapTest` requires). Regenerate with `make support-matrix build-manifest JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64` and verify the generated-file tests. Run focused module tests, then `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, `git diff --check` and `openspec validate 117-add-exists-and-count-subqueries --strict`. Record implementation decisions as I-numbered notes in design.md. Leave README, docs and git state untouched.

## Workflow follow-up

- Maintainer gate on plan findings P1–P5: passed 2026-11-09, all accepted (design.md, "Gate decisions").
- Archive with `/openspec-archive-change` after verification; the host commits.
