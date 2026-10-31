# Proposal

Depends on: 70-add-exists-and-count-subqueries.

## Why

Native plans close cycles, such as the LDBC q30 triangle, with a worst-case-optimal
INTERSECT over sorted adjacency. Closing cycles with extend-plus-ID-filter is
forbidden by stage 13. Intersect is a graph-native operator the project keeps
first-class.

## What Changes

- An INTERSECT operator matching the native plan shape: several build sides keyed by
  node internal ID, and a probe that intersects the neighbor ID lists per key.
- Intersection uses a sorted merge, with galloping for skewed sizes. Hash
  intersection follows only if measurements show it is needed.
- Build-side memory comes from `EXECUTION`. Spilling stays a placeholder with a
  stable diagnostic.
- **Tests:** triangles, self-loops, duplicate edges with multiplicity, empty
  neighbor lists, skew, and multiple workers.

## Non-goals

Unflat accumulate (change 54); intersect spilling.

## Capabilities

### New Capabilities
- `processor/intersect`: intersect semantics and multiplicity.

### Modified Capabilities
- `processor/pipeline-runtime`: `Intersect` implemented.

## Impact

`processor`.
