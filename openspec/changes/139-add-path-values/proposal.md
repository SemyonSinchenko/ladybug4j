# Proposal

Depends on: 138-add-node-and-rel-values, 128-add-variable-length-paths.

## Why

Change 128 runs variable-length patterns whose results do not materialize a path.
`RETURN p`, `nodes(p)`, `rels(p)` as values, and general predicates over them need the
native `RECURSIVE_REL` value. Natively that is a struct of node and relationship lists.
It needs STRUCT (change 137), LIST (change 126) and node and relationship values
(change 138).

## What Changes

- `RECURSIVE_REL` path values with the native struct-of-lists shape on the nested
  vectors of change 125.
- `nodes(p)`, `rels(p)`, `properties(nodes(p) | rels(p), 'x')`, `length(p)`, and the
  remaining native path functions at `v0.22.1`.
- Path tracking in recursive extend where the plan needs it, with the native
  path-property probe shape (`map_path_property_probe.cpp` at the tag).
- General quantifiers and list predicates over path elements, evaluated after
  enumeration exactly as native does. These are the forms the change 129 rewrite does
  not recognize, so the change 128 placeholder is lifted.
- Arrow export and the compact TUI rendering of path values.
- **Tests:**
  - path shapes for single and multiple relationship tables;
  - empty and length-1 paths;
  - nulls in properties;
  - `TRAIL` and `ACYCLIC` with values;
  - export round-trips;
  - native compatibility captures.

## Non-goals

Shortest paths (change 140).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `binder/query-binding`, `processor/pipeline-runtime`, `main/arrow-export`,
  `python/tui`.

## Impact

`binder`, `processor`, `graph`, `main`, `python`. Support-matrix: `RECURSIVE_REL` moves
from PLACEHOLDER to QUERY.
