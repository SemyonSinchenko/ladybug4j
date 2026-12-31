# Proposal: Correlate subqueries on null outer values

Status: draft stub, from change 450 (2026-12-31); not implemented; unplaced.

## Why

A correlated subquery joins its outer plan on the correlated expressions with a hash join (mark
join for EXISTS, count join for COUNT) whose keys compare under `KeyEquality.JOIN`, where a null
key matches nothing. A null outer value is still a value the subquery may read:

    UNWIND [10, NULL] AS x RETURN x, COUNT { MATCH (b:B) WHERE b.id = coalesce(x, 11) }

returns `null, 0` for the second row, though `coalesce(NULL, 11)` is 11 and a `B` with id 11
exists (expected `null, 1`); `sum(...)` over both rows gives 1 instead of 2 (upstream #1943's
expected value). Native `v0.22.1` returns the same 0 for the row form and fails the `sum` form
with "Cannot evaluate expression with type VARIABLE". Change 450 made these queries plan; the
null-key semantics were out of its scope.

## What Changes (candidate)

1. A correlated subquery join compares its correlation keys with null equal to null (the
   `GROUPING` key equality), on the build (`HashJoinBuild` keeps null keys) and on every probe
   path (`HashJoinProbe` skips null keys in several places, and the generated join stages).
2. The same for an unnested correlated optional leg, if its keys can be null.
3. Tests over null correlation values in EXISTS, COUNT and OPTIONAL MATCH, in every codegen mode.
