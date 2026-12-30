# Proposal: Resolve names and scopes like openCypher

Status: draft stub, from the audit of upstream LadybugDB issues against ladybug4j (2026-12-30). Toy repros were run on a database built by native v0.22.1 and read by ladybug4j; not implemented; unplaced.

## Why

Binder and parser rules that differ from openCypher (several copied from native):

| upstream | query | expected | ladybug4j |
|---|---|---|---|
| #1971 | `UNWIND [3,1,2] AS x RETURN -x AS x ORDER BY x` | -3, -2, -1 | -1, -2, -3 (sorts the old x); same after WITH and for `RETURN x AS y, y AS x ORDER BY x` |
| #1996 | `UNWIND [1,1,2] AS c RETURN c + 1 AS k, count(*) AS c ORDER BY c + 1` | 2/2, 3/1 | 3/1, 2/2 (native the same); `RETURN DISTINCT -x AS x ORDER BY -x` likewise |
| #1287 | `MATCH (n:P) WITH n AS m RETURN m.id` | column `m.id` | column `n.id`; `WITH n AS m, n RETURN m.id, n.id` gives two `n.id` columns |
| #1546 | `OPTIONAL MATCH path = (a)-[r:Knows*1..5]-(b) RETURN path IS NULL, r IS NULL` | two distinct names | both named `IS_NULL(r._LENGTH)`; Arrow and Python consumers drop one |
| #1967 | `MATCH p = (a:A) MATCH p = (b:B)`, `WITH 123 AS p MATCH p = (b:B)`, `MATCH p = (a:A), p = (b:B)` | binder error (TCK Match6 [21][22][25]) | accepted, silently ignored |
| #1938, #1967 | `MATCH p = (a:A) RETURN is_trail(p), nodes(p)` | true, [a] | unsupported: a node-only path is typed RECURSIVE_REL |
| #1775 | `nodes(p)[1] IN nodes(p)[2..2]` | false per row | parsed as `(x IN list)[2:2]`, binder error |
| #1855 | `RETURN [{count: 5}, {count: NULL}]` | the list | binder error: a NULL struct field is typed STRING |
| #1102 | `MATCH (n:N) WHERE n.id IN ['<uuid text>']` on a UUID column | the row | binder error STRING[] vs UUID[] (scalar `=` works; native accepts) |
| #1870 | STRUCT values with the same fields in another order in a list, CASE or UNION | combined by field name | rejected deterministically (safe; improvement) |

## What Changes (candidate)

1. ORDER BY after RETURN/WITH matches its expressions against the projection items first, then
   resolves names to the new aliases (#1971, #1996).
2. Result column names come from the item the user wrote, also after a WITH alias and after binder
   rewrites (#1287, #1546); no duplicate names unless the user wrote them.
3. A path name already in scope is a binder error; a node-only named path has the PATH type so path
   functions accept it (#1967, #1938).
4. Postfix indexing and slicing bind tighter than IN (#1775).
5. NULL struct fields take the type they meet; STRING[] literals and parameters cast element-wise to
   UUID[] like the scalar rule; struct common types unify by field name (#1855, #1102, #1870).

Not in scope: relationship uniqueness within one pattern (upstream #1752: a two-hop undirected match
over parallel edges returns 9 rows where openCypher gives 6). ladybug4j keeps native v0.22.1's
behaviour (no relationship-uniqueness filter in fixed-length patterns); the maintainer decided not to
change it (2026-12-30).

## Scope

parser, binder (projection scope, naming, types). The ORDER BY and naming fixes deviate from native; record them in `fixtures/native-v49/provenance/upstream-defects.md`.
