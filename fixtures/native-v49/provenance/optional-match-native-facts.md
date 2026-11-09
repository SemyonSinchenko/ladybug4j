# OPTIONAL MATCH facts at Ladybug v0.22.1

Sources:
- The tag `v0.22.1` checkout (`ladybug/`, `git describe` `v0.22.1`).
- The binder corpus (`fixtures/native-v49/binder/`, `python3 tools/generate-binder-fixtures.py`) and the parser corpus (`fixtures/native-v49/parser/`), both run through the released `liblbug` v0.22.1 (`liblbug-linux-x86_64.tar.gz`, asset SHA-256 `b8e793e85562e1078b4f61a50fec5e920869683368ebd47adfac389bbb1061f8`).
- The `optional-*` captures of `fixtures/native-v49/csr-scan/graph-values-db`, built by `python3 tools/generate-csr-scan-fixtures.py --database graph-values-db` with the released `lbug` v0.22.1 (`lbug_cli-linux-x86_64.tar.gz`, asset SHA-256 `554b279fd8dbab84451761beff803590235436d424bfdc54c216e27005195050`, reported version `Lbug 0.22.1`).

The manifest entry `graphValues` of `csr-scan/csr-scan-manifest.json` records every query, capture file and hash. The schema is unchanged, so the earlier captures stay identical after normalization; the database bytes change on every build (see `graph-values-native-facts.md`).

## Parsing and binding

- `oC_Match : ( OPTIONAL SP )? MATCH …` (`src/antlr4/Cypher.g4:381`). The transformer sets `MatchClauseType::OPTIONAL_MATCH` (code 1) and keeps the clause's own `WHERE` (`transform_reading_clause.cpp:27-39`).
- `bindMatchClause` (`src/binder/bind/read/bind_match.cpp:61-76`) has no optional branch and raises no optional-specific error. A scope error inside an optional `WHERE` is the plain `Binder exception: Variable z is not in scope.` (`optional-where-unknown-variable`).
- `NormalizedQueryPartMatchRewriter` merges matches only when every reading clause of the part is an unhinted `MATCH` (`normalized_query_part_match_rewriter.cpp:11-42`).
- `MatchClausePatternLabelRewriter` skips optional clauses (`match_clause_pattern_label_rewriter.cpp:12-14`).
- Native has no binder nullability.

## Planning

- `planOptionalMatch` (`src/planner/plan/plan_subquery.cpp:1874-2021`), without a mark or hint, plans one of four shapes:
  - **opening clause:** the graph followed by an `OPTIONAL_` accumulate;
  - **no correlated expression:** an `OPTIONAL_` cross product;
  - **correlated:** a `LEFT` hash join with the previous plan as the probe side, after `CorrelatedOptionalLegDecision::decide` (`src/include/planner/planner.h:56-89`). It chooses a primary-key lookup leg, an unnested leg, or a correlated leg whose build side starts from an expressions scan of the correlated expressions (`plan_join_order.cpp:320-356`).
- No leg predicate is pulled above the join.
- In correlated planning, a relationship scan with exactly one correlated endpoint is anchored on that endpoint (`plan_join_order.cpp:441-465`).
- `EXPLAIN LOGICAL` on the graph-values database agrees with the shapes Ladybug4j plans:
  - opening clause: an accumulate;
  - uncorrelated leg: a cross product;
  - a constant-filtered correlated node: one left join;
  - an outer property in the `WHERE`: an accumulate, an expressions scan, a distinct and a filter in the leg;
  - two chained legs: two of each;
  - `b.id = a.id`: an expressions scan, a distinct and a `QUERY_PRIMARY_KEY_LOOKUP`, the leg Ladybug4j rejects.

  Native `EXPLAIN` never prints a join type.

## Optimization and execution

- `CorrelatedSubqueryUnnestSolver` sets `BUILD_DEPENDS_ON_PROBE`/`PROBE_TO_BUILD` on a join whose probe child is an accumulate and links its build-side expressions scans to that accumulate (`correlated_subquery_unnest_solver.cpp:27-48`). `mapExpressionsScan` scans the accumulate's table (`map_expressions_scan.cpp:14-40`).
- `HashJoinProbe::getLeftJoinResult` emits one row with null payloads for a probe tuple without a match (`hash_join_probe.cpp:125-136`). A null flat probe key and an empty table both take that path (`join_hash_table.cpp:30-42,177-184`).
- An `OPTIONAL_` result collector appends one all-null row when nothing was collected (`result_collector.cpp:87-110`). `OPTIONAL MATCH (a:P) WHERE a.id < 0 RETURN count(*), count(a.id)` returns `1,0` (`optional-first-empty`), and the binder corpus oracle returns one null row for `OPTIONAL MATCH (a:Person) RETURN a.ID` on an empty database.
- A null-extended node value prints as the empty cell, null as a whole (`optional-node-values`), as the pattern evaluator nulls a value whose `_ID` is null (`pattern_evaluator.cpp:15-30`).
- A correlated leg's distinct keeps the null group of a null-extended outer node. Its key stays null and joins nothing: `optional-chained` returns 60 rows, one per person below 60 and predecessor.
