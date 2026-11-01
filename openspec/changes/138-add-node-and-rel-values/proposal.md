# Proposal

Depends on: 137-add-struct-map-union-types.

## Why

`RETURN n` and `RETURN r` fail today, because NODE and REL are placeholder types. Whole
node and relationship values are the most common Cypher projection after properties.
Natively they are STRUCT-shaped values (internal ID, label and properties), which nested
vectors (change 125) and STRUCT (change 137) now support.

## What Changes

- Binding of node and relationship variables as values: `RETURN n`, `RETURN r`, and
  `collect(n)` where list aggregation exists. Each value has the native struct shape and
  field order: `_ID`, `_LABEL`, the properties, and for relationships `_SRC`/`_DST`.
- For multi-label variables, property columns are unioned with nulls exactly as native
  does, verified at the pinned tag.
- Planning projects only the properties the value needs. The value is assembled in a
  STRUCT vector without per-row objects.
- Comparison, DISTINCT, grouping and ORDER BY over node and relationship values follow
  native semantics (by internal ID where native does so).
- Arrow export uses the nested export from change 125. The Python and TUI rendering of
  such values is a compact single-cell form.
- `RECURSIVE_REL` (path) values are out of scope; they arrive with change 139.
- **Tests:** single-label and multi-label variables, nulls from missing properties,
  DISTINCT and ORDER BY on values, export round-trips, plus compatibility captures of
  native result shapes.

## Non-goals

Path values (change 139); the `nodes()`/`rels()`/`properties()` functions beyond what
native requires for these shapes.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `binder/query-binding`, `planner/logical-query`, `processor/pipeline-runtime`,
  `main/arrow-export`, `python/tui`.

## Impact

`binder`, `planner`, `processor`, `main`, `python`. Support-matrix: NODE and REL move
from PLACEHOLDER to QUERY.
