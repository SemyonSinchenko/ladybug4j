# Proposal: Keep a clause's inline maps when its WHERE holds a subquery

Status: draft stub, from the maintainer's benchmark run of 2027-01-01 (ic10 at LDBC SF1 reached the
40 GiB memory budget at commit `92c580d`; it ran in 144 ms at `86912b8`); not implemented; unplaced.

## Why

Wrong results and a plan blow-up. A node or relationship inline map is dropped from its clause when
the clause's `WHERE` holds a subquery (`EXISTS`, `COUNT`) that names the same variable:

```
MATCH (person:Person {ID: 26388279067534})-[:knows*2..2]-(friend:Person)
WHERE NOT EXISTS { MATCH (friend)-[:knows]-(person) }
RETURN count(*)
```

returns 1,604,526 to 1,610,703 on LDBC SF0.1 (the count varies because of draft 524) instead of
5,974, the value of the same query with `WHERE person.ID = 26388279067534 AND ...`. The bound match
predicate is only `NOT(EXISTS {...})`; `EQUALS(person.ID, 26388279067534)` is the subquery's
predicate. The outer walk therefore starts from every person. On ic10 at SF1 that is every 2-hop walk
of the `KNOWS` graph, accumulated for the later joins, which reaches the memory budget.

Cause: `MatchBinder.bindMatch` binds the clause's `WHERE` before `rewriteMatchPattern` turns its
inline maps into equalities. The subquery in that `WHERE` reuses the enclosing clause's `NodeState`
for `person`, and its own `rewriteMatchPattern` applies the map and then clears `propertyData`, the
guard change 450 added so that an inline map belongs to its clause (#2005). When the enclosing clause
reaches its own rewrite, the map is gone. The clear came with commit `3f22df4` (2026-12-31, change
450), in the range between the two benchmark runs. Positive `EXISTS` hides the defect on
one-hop patterns (340 of 340 on the same person) because the subquery's copy of the equality
restricts the same rows; `NOT EXISTS` and any walk do not.

Native `v0.22.1` applies a node's `propertyDataExprs` in every `rewriteMatchPattern` that sees the
node and never clears them, so it keeps the equality in both the clause and the subquery.

## What Changes (candidate)

- A subquery's `rewriteMatchPattern` applies the inline maps of the variables it sees, as native
  does, but does not clear them; only the clause that wrote a map clears it after applying it. A
  prototype (a `boolean` on `rewriteMatchPattern`, `false` from `bindSubqueryPattern`) restores
  5,974 on the query above and runs the translated ic10 at SF0.1 in about 350 ms warm instead of
  about 5 s; not gated, no tests run.
- Check the other subquery-shaped bindings (pattern comprehensions, `COUNT { }`, `OPTIONAL MATCH`
  legs, `CALL` subqueries) for the same order of binding and clearing.
- The existing scenario "Inline map stays in its clause" must still hold.

## Capabilities

### Modified Capabilities
- `binder/query-binding`: "Property binding and inline maps" gains a scenario: a subquery in the
  writing clause's `WHERE` that names the variable leaves the clause's equality in place (and may
  repeat it, as native does).

## Impact

`binder` (`MatchBinder`); tests in `binder` (bound predicate) and `main` (the count above over an
in-memory source); the LDBC ic10 plan and its benchmark row.
