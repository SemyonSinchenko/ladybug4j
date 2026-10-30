# Tasks

Focused pytest runs use the venv that `pythonTest` creates under `build/python/` with
`timeout`, for example
`timeout 300s <venv>/bin/python -m pytest python/tests/test_catalog.py -q`.

## 1. Public API: catalog, completions, explain

- [x] 1.1 Add `_bridge.catalog`, `_bridge.completions`, and `_bridge.explain` wrappers next to `memory_status`/`profile` (design D1); verify with the architecture test that `_bridge` stays the only `jpype` importer
- [x] 1.2 Add `Database.catalog()` and `Database.completions(text, cursor)` with the argument validation and closed-database error of D1, with people-facing docstrings; verify with a new `test_catalog.py` covering the spec's "Database catalog" and "Completions" scenarios (Person primary key and index mode, `REL` rows, closed database, `Person`/9 and `RETURN`/10, a non-ASCII string before the word, malformed text, cursor 7 and -1, non-`str`/`bool` arguments)
- [x] 1.3 Add `Connection.explain(query, codegen=False)` returning the joined lines; verify with a new `test_explain.py` covering physical plan (equal to the joined Java `line` rows, no `CLIENT_RESULTS` holder left), codegen report differing from it, `LBJ-client-parser`, and `LBJ-python-connection-closed`

## 2. Public API: opt-in query profile

- [x] 2.1 Add `LBJ-python-profile-unavailable` to `errors.py` (and to any test that lists Python codes); verify `test_errors.py` passes
- [x] 2.2 Add the `profile` keyword to `Connection.execute`, `_ResultState.want_profile`, `capture_profile()` with the bounded retry on `LBJ-client-invalid-state`, and `QueryResult.get_profile()` (D1); verify with a new `test_profile.py` covering whole read, batch reads (collector `output_rows` equals rows read), not requested, closed before the end, and `CLIENT_RESULTS` bytes returning after release
- [x] 2.3 Switch `conftest.profile` to the public API and drop private helpers it no longer needs; update the "Upstream-shaped public API" test to list the new methods; verify the existing tests that use `conftest.profile` still pass

## 3. TUI layout, tabs, and statement spans

- [x] 3.1 Add `statements.statement_span(text, offset)` and the offset/location helpers of D4; verify with unit tests in `test_tui_statements.py` and a new `test_tui_completion.py` (multi-statement buffer, `;` in strings and comments, multi-line, non-ASCII)
- [x] 3.2 Add `keys.py` with the key table of D10 and build `TuiApp.BINDINGS` from it, with the existing change 41 keys moved into it unchanged; verify with a unit test that every declared binding of the TUI classes is in the table for its region and every table row with an action is bound
- [x] 3.3 Restructure `TuiApp.compose` into the D3 layout (hidden schema slot, `TabbedContent` with Results/Explain/Profile/Memory, no `Footer`), add `F7` next tab and `F6`/`Shift+F6` focus cycling, and make running a query activate Results; verify with pilot tests for "Switch tabs", "Cycle through regions", and "Hidden schema browser is skipped", plus the existing `test_tui_app.py`, `test_tui_results.py`, and `test_tui_cancel.py` (adjusted only where they asserted the footer)
- [x] 3.4 Implement the pure `help_line(entries, width)` and `HelpLine` following the focused region (D10); verify with unit tests for ordering, the trailing key-map entry (`f1` in the editor, `?` elsewhere), and truncation at 60 columns, and pilot tests for the modified "Start screen", "Follows focus", and "Narrow terminal"
- [x] 3.5 Implement `KeyMapScreen`, `F1` everywhere, `?` outside the editor, and the key-map check in every priority action (D10); verify with pilot tests for "Open from the results", "Question mark in the editor", "Close without effect" (using `_blocking.BlockedDatabase`), and "Every key is listed" over each region
- [x] 3.6 Add the editor's emacs-style movement and editing keys, the kill buffer with `Ctrl+Y`, `Ctrl+T`, `Ctrl+_`, `Ctrl+G`, and redo on `Ctrl+Shift+Z` (D11), all as rows of the key table; verify Textual's key names for the `Alt` and `Ctrl+_` keys in the pinned version, and add pilot tests for "Character and word movement", "Line and buffer ends", "Kill and yank", "Consecutive kills join", "Transpose", and an `Alt+F` press that does not trigger `Esc`
- [x] 3.7 Move history to `Up`/`Ctrl+P` on the first line, `Down`/`Ctrl+N` on the last line, and `Alt+P`/`Alt+N` anywhere, with the saved draft in `History` (D11); verify with unit tests for the draft in `test_tui_history.py` and pilot tests for "Recall the previous statement", "History survives a restart", "Up moves within a multi-line buffer first", and "The unsaved buffer comes back"
- [x] 3.8 Add `Ctrl+N`/`Ctrl+P`, `Alt+<`/`Alt+>`, and for the grid and panes `Ctrl+F`/`Ctrl+B` and `Ctrl+V`/`Alt+V`, to the grid, schema tree, panes, and key map (D11); verify with pilot tests for "Results grid" and "Listed together" (the "Completion menu" scenario is covered in 4.2)

## 4. Completion

- [x] 4.1 Implement the debounce trigger, `Ctrl+Space`, the `group="completion"` worker with generation numbers, and the staleness check (D4); verify with pilot tests for "Label candidates", "Statement in a multi-statement buffer", "No candidates", "Fast typing" (count requests through a test seam), and "Text changed during a request" (a completion worker held by a test-controlled event)
- [x] 4.2 Implement `CompletionMenu` and the priority `Up`/`Down`/`Tab`/`Enter` bindings with `SkipAction` when closed, `Ctrl+N`/`Ctrl+P`, plus `Esc` and `Ctrl+G` closing the menu and the `COMPLETION` help line region; verify with pilot tests for "Completion menu open", the "Completion menu" scenario of the emacs-style navigation requirement, "Ctrl+G closes the completion menu", "Insert a label", "Insert in the middle of a buffer", "Select another candidate", "Esc closes the completion menu", "Cancel with nothing running", and that `Enter`, arrows, and `Tab` indentation still edit normally with the menu closed

## 5. Schema browser

- [x] 5.1 Implement the pure `schema.groups(rows)` and label text; verify with unit tests on hand-built catalog rows (primary key, index mode, unsupported type, `REL` grouping, catalog order)
- [x] 5.2 Implement `SchemaTree`, the `group="catalog"` worker, `F2` toggle with focus moves, and name insertion on select (D5); verify with pilot tests for "Navigate to a property", "Relationship tables", "Insert a name", and "Hide and show" on the benchmark fixture

## 6. Explain and profile panes

- [x] 6.1 Implement `ExplainPane`, `F3`/`F4`, and the `group="explain"` worker (D6); verify with pilot tests for "Physical plan", "Code generation report", "Explain error", and "Nothing to explain", comparing the pane text to `Connection.explain`
- [x] 6.2 Implement the pure `profile.lines` (D7); verify with unit tests on hand-built profile rows (pipeline lines, operator columns, only non-zero extra metrics, unit formatting)
- [x] 6.3 Run queries with `profile=True`, post `ProfileRead` from the query worker, and render it in `ProfilePane`; verify with pilot tests for "Profile after a query", "Cut query" (the 131,080-row fixture with a small `max_rows`), and "Failed query"

## 7. Memory pane and closing the result

- [x] 7.1 Make `memory_summary` take rows, add the pure `memory_lines(rows, shown)`, and post rows from the memory worker (D8); verify with updated `test_tui_status.py` unit tests on hand-built rows
- [x] 7.2 Implement `MemoryPane`, refresh on tab activation, and `F8` close result; verify with pilot tests for "Pools and holders", "Release the pinned result", and "Close while running" (using `_blocking.BlockedDatabase`)
- [x] 7.3 Add the pilot test for "Side tables hold no result memory": open the schema, a completion menu, Explain, Profile, and Memory, press `F8`, and assert no `CLIENT_RESULTS` holder remains

## 8. Support matrix and gates

- [x] 8.1 Update the `PYTHON_EMBEDDING` and `PYTHON_TUI` scope text in `MainContracts` and both rows of `docs/not-for-humans/architecture-map.md` (D9); regenerate with `make support-matrix` and `make build-manifest`; verify `ArchitectureMapTest` and the support-matrix tests pass
- [x] 8.2 Run the full Python suite with `timeout 600s ./gradlew pythonTest --no-daemon` and confirm the architecture check still reports no private import in `tui/**`
- [x] 8.3 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`; check known flaky tests alone before blaming the change

## Workflow follow-up

- The maintainer commits from the host; confirm `git status --porcelain` shows nothing of the change left untracked.
- Archive the change with `/openspec-archive-change` after review, syncing the `python/embedding` and `python/tui` deltas into the main specs.
