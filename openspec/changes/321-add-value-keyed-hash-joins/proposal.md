# Proposal

Depends on: 003-strip-narration-and-restructure-packages. Extension-type keys follow
333-add-extension-types-and-arrow-breadth, which runs later (order of 2026-12-26).

Status: draft stub from the 2026-12-11 reset; scope to be designed.

## Why

Joins and correlated subqueries keyed on property values are the largest functional gap in the
read path, and they have never had an owner:

- `processor/id-hash-join` joins on node internal IDs only; joins keyed on values (`WHERE b.x =
  a.x`, `WHERE b.x > a.x` legs) and property-correlated OPTIONAL MATCH, EXISTS and COUNT fail
  ("no owner", changes 116 P2 and 117; `processor/relational-operators` "Failure in multi-part, optional, and subquery plans"). The hash core of change 36 already supports any key type.
- `processor/relational-operators` "Unmapped operators fail before side effects" lists hash joins on keys
  other than node internal IDs as unmapped; this change maps them.
- Change 144 left an unowned obligation: value-keyed correlation must compare INTERVAL keys by all
  three fields.
- Undirected relationship values and path values have no owner (changes 113-114,
  `binder/query-binding`).

## What Changes

- Hash joins keyed on property values of any admitted key type (equality), including mark and
  count joins for correlated OPTIONAL MATCH, EXISTS and COUNT keyed on values.
- Non-equality correlation (`b.x > a.x`) planned as a filtered join or nested-loop leg, chosen by
  the design.
- INTERVAL keys compared by all three fields; extension-type keys through their registered
  comparison.
- Undirected relationship and path values.
- Recursive relationships and named paths inside OPTIONAL MATCH and subqueries, and carried through
  WITH (115 P3, 116 P4, 117).
- Subqueries in an OPTIONAL MATCH WHERE, in lambda or quantifier bodies, and in unprojected
  ORDER BY keys (117 P4).
- Narrower key encodings for distinct and hash state, such as INTERNAL_ID in 8 bytes (124.7: b02
  medium distinct state above 4 GiB).
- Resolve the stale deferred-operator requirement; rename the join capability if it no longer joins
  only on IDs.

## Non-goals

- Spilling root-pipeline probes (change 140's unnumbered follow-up, still unowned); plan
  alternatives beyond the default rules (013-2).

## Capabilities

### Modified Capabilities
- `processor/id-hash-join` (rename to be decided), `processor/hash-table`.
- `planner/logical-query`, `optimizer/rules`: value-keyed join planning and decorrelation.
- `binder/query-binding`, `function/graph-values`: undirected relationship and path values.
- `processor/pipeline-runtime`: the deferred-operator requirement.

## Impact

`processor`, `planner`, `optimizer`, `binder`, `function`, query corpus tests.
