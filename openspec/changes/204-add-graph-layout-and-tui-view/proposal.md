# Proposal

Depends on: 149-add-remaining-string-functions.

Status: deferred. Not in the order table since the 2026-10-31 replan; the graph-algorithm
layer, the graph layout view and the Valhalla spike wait for a maintainer decision. The
`Depends on` line above reflects the pre-replan order and is re-set when the change is
scheduled again.

## Why

The maintainer wants to see query subgraphs in the TUI. Layout runs on the backend, so the TUI only renders coordinates.

## What Changes

- A `layout` table function: given a bounded subgraph (query result or projected
  graph, with a node limit), it computes a force-directed layout (Fruchterman–Reingold
  or ForceAtlas2, primitive and off-heap) and returns `(node, x, y)` plus edges as
  Arrow.
- A TUI graph pane renders with a braille canvas, or with the kitty/sixel image
  protocols when the terminal supports them, plus an "open as HTML" export.
- Hard node and edge limits, with a clear message when exceeded.

## Non-goals

Interactive large-graph visualization.

## Capabilities

### New Capabilities
- `graph/layout`: layout function and limits.

### Modified Capabilities
- `python/tui`: graph pane.

## Impact

`graph`, `python/`.
