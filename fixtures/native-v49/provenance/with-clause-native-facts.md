# WITH clause facts at Ladybug v0.22.1

Source: the tag `v0.22.1` checkout (`ladybug/`, `git describe` `v0.22.1`); the binder corpus
(`fixtures/native-v49/binder/`, `python3 tools/generate-binder-fixtures.py`) and the parser corpus
(`fixtures/native-v49/parser/`), both run through the released `liblbug` v0.22.1
(`liblbug-linux-x86_64.tar.gz`, asset SHA-256
`b8e793e85562e1078b4f61a50fec5e920869683368ebd47adfac389bbb1061f8`); and the `with-*` and
`return-star` captures of `fixtures/native-v49/csr-scan/graph-values-db`, built by
`python3 tools/generate-csr-scan-fixtures.py --database graph-values-db` with the released `lbug`
v0.22.1 (`lbug_cli-linux-x86_64.tar.gz`, asset SHA-256
`554b279fd8dbab84451761beff803590235436d424bfdc54c216e27005195050`, reported version
`Lbug 0.22.1`). The manifest entry `graphValues` of `csr-scan/csr-scan-manifest.json` records every
query, capture file and hash. The schema is unchanged, so the earlier captures stay identical
after normalization; the database bytes change on every build (see
`graph-values-native-facts.md`).

## Parsing

- `oC_MultiPartQuery` holds one `iC_QueryPart` per `WITH`; a query that ends with `WITH` is an
  ANTLR syntax error (`error-query-ends-with-with`: mismatched input `<EOF>` at offset 23).
- `*` is only the first projection item (`oC_ProjectionItems`), and native records it as an
  `ExpressionType::STAR` expression that the binder expands.

## Binding

- `bindWithClause` (`src/binder/bind/bind_projection_clause.cpp:56-80`) runs, in order: the
  projection list (a star expands the scope and fails on an empty scope), the alias check, the
  unique-name check (only for `WITH`), the projection body, the `ORDER BY` without `SKIP`/`LIMIT`
  check, the scope reset to the aliases, and the `WHERE`. None of its errors carries a location.
- The `WHERE` binds after the reset: `WITH a, COUNT(b) AS c WHERE COUNT(b) > 1` fails with
  `Binder exception: Variable b is not in scope.` (`with-where-aggregate-over-dropped-variable`).
  An aggregate in the `WHERE` that is not projected binds and fails while executing with
  `Cannot evaluate expression with type AGGREGATE_FUNCTION.`
  (`with-where-aggregate-not-projected`).
- In a later projection list, an aggregate whose structural unique name occurs in the scope gets a
  fresh unique name (`bind_function_expression.cpp:266-279`): `with-fresh-aggregate` returns the
  column `COUNT(b._ID)` next to the carried `c`.
- Aliases live on shared expression objects: `WITH a AS k, a AS j RETURN k, j` has the columns
  `j, j` (`with-renamed-node-twice`), while `RETURN a AS x, a AS y` keeps `x, y`
  (`return-repeated-node-aliases`), because `RETURN` computes its column names before setting the
  aliases. Ladybug4j departs from this on purpose (change 135.17, D6): each item keeps its own
  alias on its own copy of the expression, both copies keeping the one unique name, so
  `with-renamed-node-twice` returns `k, j` and is recorded as `beyond-native` with
  `native-failure: defect`.
- `WithClauseProjectionRewriter` (`src/binder/rewriter/with_clause_projection_rewriter.cpp`) runs
  first among the bound-statement rewriters. A carried node becomes its `_ID` plus the properties
  the statement reads; a carried relationship becomes its endpoints' and its own `_ID` plus its read
  properties; constant items are dropped from parts without `ORDER BY` or aggregates. A node value
  returned after `WITH` carries every property (`with-node-value`).
- A carried named path binds natively, but `MATCH p = … WITH p RETURN length(p)` fails while
  executing with `Cannot evaluate expression with type PROPERTY.`; Ladybug4j rejects carried paths
  and recursive relationships while binding.

## Planning

- `planQueryPart` (`src/planner/plan/plan_single_query.cpp:29-45`) appends the reading clauses, the
  projection body and a filter for the `WHERE`; a `WITH` adds no accumulate.
- A correlated `MATCH` is an inner hash join on the carried node IDs with the previous plan as the
  probe side; inside the build side a correlated node is an ID-only scan whose node-ID domain is
  capped at the previous plan's cardinality (`plan_join_order.cpp:292-317`,
  `cardinality_estimator.cpp:155-159`). A graph made only of carried nodes is skipped unless every
  graph would be (`plan_join_order.cpp:101-127`).
- `MATCH (a) WITH a MATCH (a), (b)-[:KNOWS]->(c)` fails natively with `unordered_map::at`: the join
  keys include the node of the skipped graph.
- The group-key predicate pushdown moves `WITH … WHERE` conjuncts over grouping keys below the
  aggregate (`group_key_predicate_push_down_optimizer.cpp`; `with-group-key-predicate`), and a nested
  limit caps its count at the outer demand (`limit_push_down_optimizer.cpp:42-60`;
  `with-nested-limit`).

## Native defect: semi mask below a WITH top-k

`with-order-limit-match`,
`MATCH (a:P) WITH a ORDER BY a.id LIMIT 30 MATCH (a)-[:LIKES]->(q:Q) RETURN a.id, q.id ORDER BY a.id, q.id`,
returns 30 rows natively, for persons 0, 5, …, 145. The first 30 persons include only six with a
`LIKES` edge (0, 5, …, 25), so the correct result has 6 rows. The build-to-probe semi mask of the
join that reads `q`'s properties is placed on the scan of `P` below the top-k, which then keeps the
first 30 persons that have an edge. On a fresh database with the released `lbug`:

- `CALL enable_semi_mask=false;` before the query gives the 6 correct rows;
- `RETURN a.id ORDER BY a.id` or `RETURN count(*)`, with no property join, gives 6;
- 100 persons instead of 2,500 give 6, so the cost model decides whether it happens.

Ladybug4j keeps the mask above a limit, a skip, an order-by with a limit and a capped distinct, and
returns the 6 correct rows; its compatibility test checks them against the capture, from which it
keeps the rows with `a.id < 30`.
