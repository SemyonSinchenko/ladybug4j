# Proposal

Depends on: 37-add-python-cli-and-config.

## Why

The maintainer wants an interactive environment for exploring and measuring the
engine: a code editor, results, and layout. It is built only on the public Python API,
so it exercises the same base as library users.

## What Changes

- A Textual application in `ladybug4j.tui`. It may import only the public `ladybug4j`
  API, never `_bridge` or `jpype`, and a pytest architecture check enforces this.
- **Layout:**
  - a Cypher editor with syntax highlighting, multi-statement buffers, and history;
  - a results grid virtualized over Arrow batches, so large results are never
    converted wholesale to Python objects;
  - a status bar with timing, row count, and the memory-pool summary from
    `memoryStatus()`.
- Queries run in a worker thread. The UI stays responsive, and `Esc`/`Ctrl-C` calls
  `cancel`.
- Results are closed when replaced, so `CLIENT_RESULTS` does not grow without bound.
- **Tests:** Textual pilot tests for run, cancel, result replacement, and error
  display.

## Non-goals

Completion, explain and schema panes (change 39); graph view (change 82).

## Capabilities

### New Capabilities
- `python/tui`: layout, execution, cancellation, and result lifetime in the UI.

### Modified Capabilities
None.

## Impact

`python/` only. Adds the Textual dependency (pinned).
