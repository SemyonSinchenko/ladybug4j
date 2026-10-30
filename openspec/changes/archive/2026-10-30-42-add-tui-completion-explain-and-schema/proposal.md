# Proposal

Depends on: 41-add-tui-editor-and-results.

## Why

Exploration needs schema awareness and visibility into plans and codegen. All of it
comes from `ClientSession` as Arrow, so the TUI has no private data path.

`ClientSession` already exports the catalog, completion, explain, and profile tables, but
the public Python API offers none of them, and the TUI may use only that API. As in change
41, this change adds them to the public API instead of letting the TUI reach the bridge.

## What Changes

- **Public Python API additions** (used by the TUI, available to every library user):
  `Database.catalog()` and `Database.completions(text, cursor)` as `pyarrow.Table`s,
  `Connection.explain(query, codegen=False)` as text, and an opt-in
  `execute(..., profile=True)` with `QueryResult.get_profile()` as a `pyarrow.Table`.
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
- **Help line and key map**, as in lazygit: a single line at the very bottom shows the most
  common keys of the region that has focus, and `F1` (or `?` outside the editor) opens a
  key map listing every key of that region and every key that works everywhere. It replaces
  the footer. `F6`/`Shift+F6` move focus between the editor, the schema browser, and the
  active tab.
- **Emacs-style keys**, as in a Linux terminal's readline: `Ctrl+F/B/P/N/A/E`, `Alt+F/B`,
  `Alt+</>`, kill and yank (`Ctrl+K/U/W/Y`, `Alt+D`), `Ctrl+T`, `Ctrl+_`, and `Ctrl+G` in the
  editor, and `Ctrl+N/P`, `Ctrl+V`/`Alt+V` navigation elsewhere. `Up`/`Ctrl+P` on the first
  line recall history, as in readline; `Alt+P/N` recall it from any line. Redo moves to
  `Ctrl+Shift+Z`, and the next-tab key is `F7`, because `Ctrl+Y` and `Ctrl+T` take their
  readline meaning. `Ctrl+R` stays the run key; reverse history search is not offered.
- **Tests:** pilot tests for completion insertion, schema navigation, and explain
  rendering; pytest tests for the API additions.
- **Support matrix:** the embedding and TUI entries name the additions.

## Non-goals

Graph visualization (change 85).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `python/tui`: completion, schema, explain, profile, and memory panes; focus regions,
  the context help line, the key map,
  emacs-style keys, and history recall from `Up`/`Ctrl+P`.
- `python/embedding`: public `Database.catalog`, `Database.completions`,
  `Connection.explain`, and the opt-in query profile.

## Impact

- `python/`: the package and its tests. No new Python dependency.
- `main` (Java): only the scope text of the embedding and TUI entries in `MainContracts`;
  regenerated `support-matrix.json` and `build-manifest.json`. No Java behavior changes.
- `docs/not-for-humans/architecture-map.md`: the updated embedding and TUI rows.
