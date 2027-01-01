# Proposal: Drop unread relationship IDs and path values through WITH

Status: draft stub, from change 499 (2027-01-01); not implemented; unplaced.

## Why

After 499, a `WITH *` before `RETURN` still carries what no later clause reads when it is not a
property (laptop probe, LDBC SF0.1): a relationship's internal ID (shapes ic05 `h._ID`, ic11 `w._ID`
in hash-join build payloads) and a named path whose only later use is `length(p)` (shape ic13: the
shortest path tracks its node and relationship IDs, adds an accumulate and a join, 3x on a 14 ms
query).

## What Changes (candidate)

- Drop a relationship internal ID from a projection below the result when nothing above reads it
  (relationship uniqueness does not span query parts).
- Let the path-value analysis see through a pass-through `WITH *`: a path carried but only measured
  later needs no node or relationship tracking.

## Impact

`optimizer` (`ProjectionPushDownOptimizer`), `planner`/`binder` (path tracking).
