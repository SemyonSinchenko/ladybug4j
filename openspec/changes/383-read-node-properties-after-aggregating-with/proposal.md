# Proposal: Node properties after an aggregating WITH

Status: draft stub from the benchmark analysis of 2026-12-27; scope to be designed.

## Why

A property of a node that is a grouping key of an aggregating `WITH`, read in that `WITH`'s
`ORDER BY` (or later) when the aggregate did not project the property, binds as
`STRUCT_EXTRACT(node, 'prop')` over a pattern node, which `ExpressionBinder.bindStructExtract`
rejects: `native built-in function STRUCT_EXTRACT over NODE: friend.lastName is not implemented`.
SNB Interactive ic1 (`WITH min(length(path)) AS distance, friend ORDER BY distance, friend.lastName`)
and SNB BI bi4 (`WITH forum, max(numberOfMembers) ... ORDER BY ..., forum.id`) fail this way on run
`aws-all-main` and on the current tree (local SF0.1).

## What Changes

- When `ORDER BY` after an aggregate reads a property of a grouped node, carry the property as an
  aggregate payload of the node's internal-ID key (the same dependency `ValueKeys` already uses for
  node values), or bind it as a field read of the node value, whichever matches native's result
  order and null handling.
- A binder scenario and a query test per shape: `ORDER BY` after `WITH` aggregate, `RETURN`
  aggregate, and `DISTINCT`.

## Capabilities

### Modified Capabilities
- `binder/query-binding`, `planner/logical-query`

## Impact

`binder`, `planner`; ic1 additionally needs `COLLECT` (369).
