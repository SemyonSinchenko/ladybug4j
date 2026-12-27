# EXISTS and COUNT subquery facts at Ladybug v0.22.1

Sources:
- The tag `v0.22.1` checkout (`ladybug/`, `git describe` `v0.22.1`).
- The parser and binder corpora (`fixtures/native-v49/parser/`, `fixtures/native-v49/binder/`) and the expression fixture (`fixtures/native-v49/expression/`), run through the released `liblbug` v0.22.1 (`liblbug-linux-x86_64.tar.gz`, asset SHA-256 `b8e793e85562e1078b4f61a50fec5e920869683368ebd47adfac389bbb1061f8`).
- The `subquery-*` captures of `fixtures/native-v49/csr-scan/graph-values-db`, built by `python3 tools/generate-csr-scan-fixtures.py --database graph-values-db` with the released `lbug` v0.22.1 (`lbug_cli-linux-x86_64.tar.gz`, asset SHA-256 `554b279fd8dbab84451761beff803590235436d424bfdc54c216e27005195050`, reported version `Lbug 0.22.1`).
- `EXPLAIN LOGICAL` of the same `lbug`, over an empty in-memory database with the benchmark schema, and over a copy of the graph-values database.

The manifest entry `graphValues` of `csr-scan/csr-scan-manifest.json` records every query, capture file and hash.

The database gains one relationship table, `FOLLOWS(FROM P TO P, MANY_MANY)`, after every earlier table, so the earlier table IDs are unchanged. It holds `i -> i+1` for persons 0..34, `i -> i+2` unless `i % 3 == 0`, and `i+1 -> i` when `i % 4 == 0`. After rebuilding, every earlier `*.expected.json` and `*.txt` capture is byte-identical; only the shell timing lines of the `*.raw.txt` files differ.

## Parsing and binding

- `oC_ExistCountSubquery : (EXISTS | COUNT) SP? '{' SP? MATCH SP? oC_Pattern ( SP? oC_Where )? ( SP? iC_Hint )? SP? '}'` (`src/antlr4/Cypher.g4`). The short form without `MATCH` is a syntax error (parser corpus `error-subquery-short-form`).
- `transformPathPattern` turns a bare pattern into an `EXISTS` subquery without a WHERE (`transform_expression.cpp:554-563`). `transformExistCountSubquery` keeps a join hint (`:565-577`), which native accepts and Ladybug4j rejects.
- `bindSubqueryExpression` (`bind_subquery_expression.cpp:19-71`) binds the pattern, then the WHERE, then names the subquery, then its `COUNT_STAR`, then the literal `0`, and restores the scope.
  - The projection takes the subquery's unique name, `COUNT_STAR` for `COUNT` and `COUNT_STAR > 0` for `EXISTS`. Because native renames the shared `COUNT_STAR` object, the aggregate of a `COUNT` subquery itself carries the subquery's name.
  - Unaliased, the column is named by the raw text (binder corpus `subquery-projected-unaliased`).
- `NOT` binds through `bindBooleanExpression` with `NOT(child)` as its name and `Not::operation` semantics: null in, null out (`boolean_functions.h:114-118`, expression fixture `not` records, binder corpus `fold-not-truth-table`).
- A subquery has no expression children natively. `ExpressionVisitor::visit` walks only `Expression::children`, so each visitor sees what its `visitSubqueryExpr` adds:
  - the dependent-variable collector: the query nodes' unique names, then the WHERE;
  - the property collector: the non-empty, non-recursive relationships' internal IDs, then the WHERE;
  - the group-dependency analyzer: the query nodes' internal IDs, then the WHERE (`flatten_resolver.cpp:210-217`).
- Native defects Ladybug4j does not port:
  - **Empty alias.** Without aggregation, `ORDER BY` binds over a scope holding every `RETURN` item under its alias, and an unaliased item's alias is empty. `bindQueryRel` and `bindQueryNode` then look up the empty name of an anonymous pattern element (`bind_graph_pattern.cpp:215-224`).
    - So `MATCH (a:Person) RETURN a.ID ORDER BY COUNT { MATCH (a)-[:knows]->(b:Person) }` fails with `Binder exception: a.ID has data type INT64 but REL was expected.`
    - Ladybug4j reports the subquery position as unsupported. The corpus pins the aliased form, `subquery-in-order-by`.
  - **Subquery in a lambda.** A subquery in a lambda or quantifier body hits `UNREACHABLE_CODE` in `ParsedSubqueryExpression::copy` (`parsed_subquery_expression.h:44`) while preparing.

## Planning

- `planSubqueryIfNecessary` (`plan_subquery.cpp:2158-2169`) runs from `appendFilter` and `appendProjection` and plans each top-level subquery not yet in scope. `planSubquery` (`:2084-2156`) chooses one of three strategies:
  - **uncorrelated:** an aggregate, plus a projection for `EXISTS`, then a cross product;
  - **unnested:** when `SubqueryPredicatePullUpAnalyzer` (`:291-361`, constant equalities routed) passes;
  - **correlated:** otherwise, an accumulate of the correlated expressions with keys `(e, e)`.
- `EXISTS` plans `appendMarkJoin` (`append_join.cpp:101-118`), which sets no SIP prohibition. `COUNT` plans an aggregate grouped by the build keys, then `appendHashJoin` of type `COUNT`.
- A predicate is assigned to a query graph only when every variable it reads is in that graph (`QueryGraph::canProjectExpression`, `query_graph.cpp:231-240`). A pattern expression over outer nodes only, such as q8's and q9's, is therefore placed during join enumeration; any other subquery is filtered after the graphs.
- `LogicalHashJoin::computeFactorizedSchema` places the mark in the first probe key's group and materializes nothing from a mark join's build side (`logical_hash_join.cpp:73-83,120-131`). `getExpressionsForPrinting` prints the keys only, so native `EXPLAIN` shows neither the join type nor the mark.
- `EXPLAIN LOGICAL` over the benchmark schema agrees with Ladybug4j's strategies, keys and operator order for:
  - the negated pattern (an unnested mark join on `a._ID` and `b._ID`);
  - the projected count (a count join over an aggregate keyed on `a._ID`);
  - nested `EXISTS` (the inner mark join in the outer build side);
  - the property-correlated `EXISTS` (accumulate probe, distinct expressions-scan build).
- `SUM(COUNT { … })`: the projection above the aggregate plans the subquery again where it is out of scope, an uncorrelated cross product that `CountRelTableOptimizer` turns into `COUNT_REL_TABLE`.
- An uncorrelated `EXISTS` filter appears both above its cross product and in its build side. Ladybug4j's filter push-down only moves it into the build side; the plan fails at mapping either way.
- The fork's `CountRelTableOptimizer` rewrites LSQB q9's shape into `CountAntiEdgeChain` (`count_rel_table_optimizer.cpp:120-621`), which Ladybug4j keeps as a placeholder sub-rule.

## Execution

- `getMarkJoinResult` writes a non-null mark per flat tuple or per selected unflat position, and `getCountJoinResult` writes `0` for a miss (`hash_join_probe.cpp:137-162`). A null flat key and an empty table give no match (`join_hash_table.cpp:30-42,175-185`).
- **P1.** For an unflat mark probe, the code calls `discardNull` (`value_vector.cpp:66-87`), which drops null-key positions from the selection. No reachable query observed it:
  - In `subquery-null-correlated-node`, native flattens the mark join's probe key, and the two null-extended rows read `False` and `0`.
  - In a variant without the count subquery (`MATCH (a:P) WHERE a.id > 30 AND a.id < 40 OPTIONAL MATCH (a)-[:FOLLOWS]->(b:P) RETURN a.id, b.id, EXISTS { MATCH (b)-[:TAGGED]->(t:T) } AS e`), the key is flattened as well, and persons 35 and 36, whose `b` is null, read `False`.
  - Ladybug4j writes false for a null key on both paths.
- The captures cover:
  - `EXISTS` and `COUNT` in `WHERE`, in `WITH … WHERE` and in projections;
  - a correlated expressions-scan count over node IDs (`WHERE id(c) <> id(a)`);
  - a nested `EXISTS`, empty subqueries, a negated and a plain pattern expression;
  - the null-extended correlated node;
  - the LSQB q8 and q9 shapes, which return 9 and 6.
- `subquery-property-correlated` returns native's rows; Ladybug4j matches them through a value-keyed mark join (change 321; it failed at mapping with `LBJ-processor-hash-join` before).
