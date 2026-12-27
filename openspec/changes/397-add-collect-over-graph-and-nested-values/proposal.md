# Proposal: COLLECT over graph and nested values

Status: draft stub from change 369 (2026-12-27); scope to be designed.

## Why

Change 369 implemented `COLLECT` over scalar element types only (`BOOL`, integers, 128-bit types,
floats, `DATE`, timestamps, `INTERVAL`, `STRING`, `BLOB`, `UUID`). `COLLECT` over nodes,
relationships, `STRUCT`, `LIST` and other nested values stays registered but `UNIMPLEMENTED`
(`FunctionRegistry.collectsValues`), and the binder still rejects a graph value inside another
value with `LBJ-binder-unsupported-types`.

## Benchmark evidence (2026-12-27)

These benchmark queries still fail after change 369 because they collect nodes or structs:
SNB Interactive ic5 and bi13 (nodes), ic6 and ic9 (`DISTINCT` nodes, then `UNWIND`), bi14 (nodes
and a `STRUCT`).

## What Changes

- Node and relationship values (and paths) as list elements through the nested-value layout, and
  the binder admission of graph values in lists (`[n]`, `collect(n)`, `UNWIND` of such a list).
- A `COLLECT` state over nested elements: element bytes in the nested payload store
  (`NestedValues`), as the node payload of grouped aggregates does, copied on combine and spilled
  with the run.
- `collect(DISTINCT n)` keyed by the node's internal ID.

## Survey (from change 369)

- `CollectLists` keeps one linked node list per entry in the entry's `ByteStore`; a nested
  element node would hold a reference into a nested store instead of raw bytes.
- `ExpressionBinder.bindAggregateFunction` rewrites a pattern argument to its internal ID; a node
  `COLLECT` must keep the node value instead.

## Capabilities

### Modified Capabilities
- `function/nested`, `function/graph-values`, `processor/hash-aggregate`

## Impact

`binder`, `function`, `processor`, `common` vectors.
