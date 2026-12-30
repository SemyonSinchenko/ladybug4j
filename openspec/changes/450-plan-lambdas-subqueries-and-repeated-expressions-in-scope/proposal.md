# Proposal: Plan lambdas, subqueries and repeated expressions in scope

Status: draft stub, from the audit of upstream LadybugDB issues against ladybug4j (2026-12-30). Toy repros were run on a database built by native v0.22.1 and read by ladybug4j; not implemented; unplaced.

## Why

Valid queries fail with planner invariant or processor errors (no wrong results, but no answer):

| upstream | query | expected | ladybug4j |
|---|---|---|---|
| #2057 | `RETURN any(x IN [1, 2] WHERE x = $n)` with n = 2 (also `list_transform`, `list_filter` with `$n`) | true | PlannerInvariantException "consumes ... outside its input scope" |
| #2005 | `UNWIND [20, 30] AS v MATCH (a:A {flag: v}) WITH a MATCH (a)-[:S]->(b) RETURN a.id, b.id` | 2 rows | invariant: the map predicate of a is re-applied after WITH, where v is out of scope |
| #1943 | `UNWIND [10, NULL] AS x RETURN sum(COUNT { MATCH (b:B) WHERE b.id = coalesce(x, 11) })` | 2 | invariant: correlation inside a function in an aggregate argument not exposed |
| #1942 | `MATCH (a:A) OPTIONAL MATCH (a)-[:E]->(b) WITH a, b WHERE NOT EXISTS { MATCH (b) } RETURN a.id` | 2, 4 | invariant: WITH predicate not directly above its projection |
| #1959 | `MATCH (a:A)-[e:E*1..1 (r, n \| WHERE any(x IN [20] WHERE x = r.w))]->(b:A)` | 3/4 | invariant: lambda inside a recursive edge predicate |
| #1956 | `(r, n \| WHERE r IS NOT NULL)` in a recursive pattern | all paths | invariant: only property access on r accepted |
| #619 | `any(x IN [1] WHERE p IS NOT NULL)` | evaluated per row | unsupported "quantifier predicate that does not use its variable" |
| #1282 | `UNWIND [10, 20, NULL, 5] AS x WITH x ORDER BY x + x SKIP 0 RETURN x + x AS y` | 10, 20, 40, NULL | "slot 1 is already filled" (the ORDER_BY_SCAN chunk already holds `x + x`) |
| #1989 | `MATCH (n:Team)-[:R1]->(m:Node) RETURN m.score AS c0, m.score AS c1 UNION ALL RETURN 0 AS c0, 50 AS c1` with an empty first branch | 0, 50 | 0, 0 (native 50, 50): union columns mapped by expression identity |
| (found in the audit) | `MATCH (n) RETURN count(*), sum(n.id)` with node tables whose id types differ (INT32 and INT64) | the sum | IllegalStateException "multi-table node scan ... different vector layout"; an unlabeled neighbour of a single-table rel is also not narrowed to that table |

## What Changes (candidate)

1. Parameters inside lambda and quantifier bodies bind as constants (#2057).
2. Inline property-map predicates belong to the MATCH clause that wrote them (#2005).
3. Correlation collection sees outer variables inside function calls within aggregate arguments
   (#1943); WITH predicates with subqueries are placed directly above their projection (#1942).
4. Recursive edge predicates accept list lambdas over r/n properties and r as a value (#1959, #1956);
   quantifiers whose predicate ignores the variable are evaluated once per outer row (#619).
5. A projection reuses an already materialized expression with the same unique name (#1282).
6. UNION ALL maps branch columns by position (#1989).
7. Multi-table node scans cast each table's property vector to the bound common type; an unlabeled
   neighbour is narrowed to the rel tables' endpoint tables.

## Scope

binder (lambdas, correlation), planner (WITH predicates, recursive predicates, union), processor (projection slots, multi-table scans).
