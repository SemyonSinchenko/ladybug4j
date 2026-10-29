# Proposal

Depends on: 41-add-tui-editor-and-results.

## Why

Exploration needs schema awareness and visibility into plans and codegen. All of it
comes from `ClientSession` as Arrow, so the TUI has no private data path.

## What Changes

- **Autocomplete** from `completions(text, cursor)`: ANTLR expected tokens plus
  catalog labels, relationship types and properties. Requests are debounced and
  cancel stale ones.
- **Schema browser** from `catalog()`: node and relationship tables, properties with
  types and support level, and index modes (`NATIVE`, `REBUILT`, `SCAN`).
- **Explain pane:** `EXPLAIN`, `EXPLAIN CODEGEN`, and the profile of the last query.
  The profile includes the per-phase and per-operator times from change 27's events
  where available.
- **Memory pane:** per-pool current and high-water bytes, plus pinned client results
  with a "close" action.
- **Tests:** pilot tests for completion insertion, schema navigation, and explain
  rendering.

## Non-goals

Graph visualization (change 85).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `python/tui`: completion, schema, explain, profile, and memory panes.

## Impact

`python/` only.
