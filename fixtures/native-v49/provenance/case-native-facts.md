# CASE facts at Ladybug v0.22.1

Source: the tag `v0.22.1` checkout (`ladybug/`, `git describe` `v0.22.1`), and the released `lbug`
v0.22.1 shell (`lbug_cli-linux-x86_64.tar.gz`, asset SHA-256
`554b279fd8dbab84451761beff803590235436d424bfdc54c216e27005195050`, reported version
`Lbug 0.22.1`), run on an in-memory database with the script below on stdin. The binder corpus
(`fixtures/native-v49/binder/`, `case-*` entries, released `liblbug` v0.22.1, asset SHA-256
`b8e793e85562e1078b4f61a50fec5e920869683368ebd47adfac389bbb1061f8`) pins the binding facts.

Ladybug4j copies neither behavior below; both are recorded divergences in the scalar-engine and
binder specs (change 119).

## Every branch runs over the whole batch

`CaseExpressionEvaluator::evaluate` (`src/expression_evaluator/case_evaluator.cpp:27-49`)
evaluates every THEN and the ELSE over all rows of the result state, and skips the ELSE only when
the WHENs cover every row. A branch error therefore depends on the batch's other rows:

```cypher
CREATE NODE TABLE T(id INT64, x INT64, PRIMARY KEY(id));
CREATE (:T {id: 1, x: 1}), (:T {id: 2, x: NULL}), (:T {id: 3, x: 0}), (:T {id: 4, x: 5});
MATCH (t:T) WHERE t.x IS NOT NULL RETURN t.id, CASE WHEN t.x = 0 THEN 0 ELSE 10 / t.x END AS r ORDER BY t.id;
MATCH (t:T) WHERE t.id = 3 RETURN t.id, CASE WHEN t.x = 0 THEN 0 ELSE 10 / t.x END AS r;
MATCH (t:T) WHERE t.id = 3 OR t.id = 1 RETURN t.id, CASE WHEN t.x = 0 THEN 0 ELSE 10 / t.x END AS r;
```

Captured output, in order: `Error: Runtime exception: Divide by zero.`; one row `3 | 0`; and
`Error: Runtime exception: Divide by zero.`. The row `id = 3` alone takes the THEN; with row
`id = 1` in the same batch, the ELSE runs over row 3 too and divides by zero.

## A null WHEN value in a simple CASE matches every row

`bindCaseExpression` (`src/binder/bind_expression/bind_case_expression.cpp:70-72`) rewrites a
simple CASE's null-literal WHEN value as `IS_NULL(NULL)`, not as `EQUALS(operand, NULL)`, so the
alternative is true for every row:

```cypher
MATCH (t:T) RETURN t.id, t.x, CASE t.x WHEN NULL THEN 'matched WHEN NULL' ELSE 'else' END AS r ORDER BY t.id;
UNWIND [1, 2] AS x RETURN x, CASE x WHEN NULL THEN 'matched WHEN NULL' ELSE 'else' END AS r;
```

Captured output: every row, including `x = 1`, `x = 0` and `x = 5`, has `r = matched WHEN NULL`.
The binder corpus entry `case-null-when-simple` records the column name
`CASE WHEN IS_NULL() THEN n ELSE e`.
