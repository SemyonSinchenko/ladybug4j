# Design

## Context

See proposal.md for the motivation and specs/ for the binding behavior. State this change
builds on:

- `ClientSession` already exports every table this change needs, each through the session
  table path into a consumer-allocated stream whose bytes stay in `CLIENT_RESULTS` until
  released:
  - `catalog`: `table`, `kind` (`NODE`/`REL`), `property`, `type`, `support`
    (`SUPPORTED`/`UNSUPPORTED`), `primary_key`, `index_mode`; rows follow table-ID order;
  - `completions(text, cursor)`: `candidate`, `kind` (`KEYWORD`, `LABEL`, `REL_TYPE`,
    `PROPERTY`), `replace_start`; cursor and replace start are code-point offsets;
  - `explain(query, mode)`: `line` rows; mode `0` physical plan, `1` codegen report. It opens
    its own Java `Connection`, prepares, and holds no result;
  - `profile(handle)`: `pipeline`, `operator` (`-1` for the pipeline's own rows),
    `operator_name`, `metric`, `value`. Pipeline metrics are `wall_nanos`, `cpu_nanos`,
    `workers`, `memory_high_water_bytes`; operator metrics are every `QueryProfile.Metric`
    in enum order, lower-cased (`time_nanos`, `batches`, `output_rows`, …). It is kept on the
    handle once production ended, and is lost when the handle is closed.
- The public Python API has none of the four. `_bridge` has `profile` only; `conftest.profile`
  reaches it privately and polls on `LBJ-client-invalid-state`, because Java stores the
  profile when production ends, which can follow the consumer's end of stream slightly.
- A `QueryResult` closes itself, and with it the Java handle, as soon as its stream ends
  (whole read, or `read_next_batch` returning `None`). After that the profile is gone.
- The engine rejects `EXPLAIN` and `PROFILE` statement prefixes (`UnsupportedSyntax.EXPLAIN`,
  `PROFILE`), so the TUI cannot get plans by sending query text; it needs the explain call.
- Change 27's prepare-phase times exist only as JFR events (`ladybug4j.PreparePhase`); no
  client table carries them. Pipeline and operator times are in the profile table.
- The change 41 TUI: `app.py` with a query worker and a memory worker, `CypherEditor`
  (`TextArea`, `tab_behavior="indent"`), `ResultGrid`, `StatusBar`, `statements.statement_at`.
  `TextArea` binds `ctrl+a/e/w/d/x/c/v/u/k/z/y`; `ctrl+space` and `F1`–`F8` other than `F5`
  are free in the app. Change 41 bound `ctrl+p`/`ctrl+n` to history and `ctrl+r` to run.

## Goals / Non-Goals

**Goals:**

- The TUI stays a pure client of the public API; every new table is a public call.
- No Java call on the event loop except the non-blocking `Connection.interrupt`.
- The only `CLIENT_RESULTS` holder the TUI keeps is the shown result.

**Non-Goals:**

- Prepare-phase times (parse, bind, plan, optimize, map, codegen) in the profile pane. They
  are JFR-only, and exposing them needs a `ClientSession` change; the proposal's "where
  available" is read as "the profile table's pipeline and operator times". The pane adds the
  TUI's own time to first batch and total time.
- Graph visualization (change 85); completion of parameters, functions, or variables bound
  earlier in the statement (the engine does not offer them); editing the schema.
- Changing the Java facade, including the Javadoc mismatch recorded in change 41.

## Decisions

### D1. Public API additions

- **`Database.catalog()`** and **`Database.completions(text, cursor)`** live on `Database`,
  next to `memory_status()`, because they are session calls about the database, not about a
  connection's queries. Both use `_stream.import_filled(...).read_all()` like
  `memory_status`, and raise `LBJ-python-database-closed` when closed. `completions`
  validates `text` (a `str`) and `cursor` (an `int`, not `bool`, in `0..len(text)`) and
  raises `LBJ-python-invalid-argument` before calling Java. A Python `str` index is a code
  point, which is exactly the Java cursor unit, so no conversion is needed. `_bridge` gains
  `catalog`, `completions`, and `explain` wrappers.
- **`Connection.explain(query, codegen=False) -> str`** calls `_bridge.explain` with mode
  `1 if codegen else 0`, imports the `line` table, and returns `"\n".join(lines)`. A `str`
  is what users print; the table is plan-sized. It calls Java directly like `prepare` in
  `execute` does: preparation is not cancellable through a handle. It validates `query` as
  `execute` does and raises `LBJ-python-connection-closed` when closed.
- **`execute(query, parameters=None, *, profile=False)`** and
  **`QueryResult.get_profile() -> pa.Table`.** With `profile=True` the result's state is
  marked `want_profile`. On the path that observes the end of the stream (`read_all` and
  `read_next_batch` returning `None`), right after `ended = True` and before the result
  closes its handle, the state calls `capture_profile()`: it imports `_bridge.profile`,
  retrying on `LBJ-client-invalid-state` every 10 ms until `_interrupt.CANCEL_WAIT_SECONDS`
  has passed, and keeps the `pa.Table` or, after the deadline, the failure. `get_profile()`
  returns the table, or raises `LBJ-python-profile-unavailable` (a plain `Ladybug4jError`,
  added to the `errors.py` table) with a message saying whether the profile was not
  requested, the result was not read to its end, or the engine did not publish it in time.
  The capture runs on the reading thread, never in the finalizer.

  Alternatives: fetch the profile for every query (one extra Java call and import per
  query for every library user, for a table most never read); keep the handle open after the
  end until `close()` (whole reads close in `finally`, so the profile would still be lost,
  and the spec's "the result is closed at the end" would have to change). The opt-in keyword
  costs nothing when unused.
- `conftest.profile` switches to `execute(query, profile=True)` and `get_profile()`;
  `conftest._import_table` goes away if nothing else uses it.

### D2. Module layout

```text
python/src/ladybug4j/tui/
├── app.py          # + layout with tabs and schema, bindings, catalog/completion/explain workers
├── completion.py   # CompletionMenu(OptionList) and the pure offset/location helpers
├── keys.py         # the one key table: Key rows → BINDINGS, help line entries, key map
├── help.py         # HelpLine(Static), KeyMapScreen(ModalScreen), pure help_line(entries, width)
├── schema.py       # SchemaTree(Tree) and the pure catalog-rows → groups function
├── panes.py        # ExplainPane, ProfilePane, MemoryPane (Static in a scroll container)
├── profile.py      # pure: profile rows + client timings → lines
├── statements.py   # + statement_span(text, offset) -> (start, end) | None
└── status.py       # memory_summary takes rows; + pure memory_lines(rows, shown)
```

All pure functions take Python rows (lists of dicts), never Arrow, and are unit-tested on
hand-built rows without Textual or a JVM.

### D3. Layout and keys

```text
Horizontal
├── SchemaTree (hidden; width 36)
└── Vertical
    ├── CypherEditor (2fr)
    └── TabbedContent (3fr): Results(ResultGrid) | Explain | Profile | Memory
StatusBar
HelpLine            # replaces Textual's Footer (D10)
```

New bindings, all listed in the key map (D10): `F2` schema, `F3` explain, `F4` codegen, `F7`
next tab, `F8` close result, `Ctrl+Space` complete (also bound as `ctrl+@`, which some
terminals send for it; the implementation checks the key name in the pinned Textual).
Completion menu keys (`Up`, `Down`, `Tab`, `Enter`) are app bindings with `priority=True`
whose actions raise `SkipAction` when the menu is closed, the same pattern as `Ctrl+C` in
change 41, so the editor keeps its own behavior otherwise. `Esc` keeps its cancel action;
the action also closes the menu, and when nothing runs it only closes the menu.

Errors of a query stay in the Results tab as in change 41; running a query activates the
Results tab.

### D4. Completion

- **Trigger.** On `TextArea.Changed` caused by typing (not by `load_text`, history recall,
  or an insertion from the menu or the schema; an `_programmatic_edit` flag suppresses
  those), if the character before the cursor is a letter, digit, `_`, `:`, or `.`, a 0.15 s
  timer is (re)started; otherwise the menu closes and a pending timer stops. `Ctrl+Space`
  requests at once.
- **Request.** `statements.statement_span(text, offset)` returns the raw span of the
  statement containing the offset (from after the previous top-level `;`, by the same lexer
  as `statement_at`, to the next one or the end). The request is
  `(generation, text, cursor_offset, span_start, statement_text, cursor - span_start)`. The
  app increments `generation` per request. The worker is
  `@work(thread=True, exclusive=True, group="completion")`: it calls
  `database.completions(statement_text, relative_cursor)`, converts the table to a list of
  `(candidate, kind, replace_start + span_start)` on the worker, drops the table, and posts
  `CompletionsRead`. A thread worker cannot be stopped mid-call; `exclusive` only marks the
  older worker cancelled, so staleness is decided on the event loop.
- **Staleness.** The handler shows candidates only if `generation` is the latest, and the
  editor's text and cursor offset equal the request's. Otherwise it drops them.
- **Offsets.** `editor.text` and `document.lines` use `\n` inside the app (`TextArea`
  normalizes line ends to the document's newline; the helpers use `document.lines`, so the
  offset of `(row, column)` is `sum(len(line) + 1 for lines before row) + column`). Columns
  are code points, matching Python and Java offsets.
- **Menu.** `CompletionMenu` is an `OptionList` on the screen's overlay layer, absolutely
  positioned one row below `editor.cursor_screen_offset`, at most 10 rows high, never
  focused (the editor keeps focus). Each option shows the candidate and a dim lower-case
  kind (`keyword`, `label`, `rel type`, `property`). No candidates → the menu stays closed.
- **Insertion.** Replace `location_of(replace_start)` .. cursor with the candidate through
  `editor.replace` (one undo step), put the cursor after it, close the menu.

### D5. Schema browser

`SchemaTree` is a Textual `Tree` with `auto_expand=False`: `Space` expands or collapses
(the `Tree` binding), `Enter` selects. The catalog is read once after mount by a
`group="catalog"` thread worker, converted to rows, and grouped by the pure
`schema.groups(rows)` into node and relationship tables in catalog order. Labels:
`firstName  STRING`, primary key adds `key`, index adds its mode (`NATIVE`, `REBUILT`,
`SCAN`), unsupported adds `unsupported` in the warning color. Group nodes are expanded,
tables collapsed. Selecting a table or property node inserts its name at the editor cursor
(through the same programmatic-edit path) and focuses the editor; group nodes do nothing.
`F2` toggles `display` and moves focus to the tree when shown, to the editor when hidden. A
catalog read failure shows `<code>: <message>` as the tree's only node. The database is
read-only, so the catalog is never re-read.

### D6. Explain pane

`F3`/`F4` pick the statement exactly as the run key does (selection, else
`statement_at`); none → status message "nothing to explain". A
`group="explain", exclusive=True` thread worker calls `connection.explain(statement,
codegen=...)` and posts `ExplainRead(title, text | None, error | None)`. The pane renders a
title (`Physical plan` or `Code generation report`) and the text through `rich.text.Text`,
never as markup, inside a scroll container; it activates the Explain tab. Explain may run
while a query runs: the Java call uses its own connection. The query state is not touched.

### D7. Profile pane

The query worker calls `execute(statement, profile=True)`. After a `done` outcome it calls
`result.get_profile()`, converts it to rows on the worker, and posts `ProfileRead(rows,
first_batch_seconds, total_seconds)`; for `cut`, `cancelled`, and `failed` it posts
`ProfileRead(None, ...)` with the reason. A `get_profile` failure is shown as
`<code>: <message>` in the pane and does not change the query outcome.
`profile.lines(rows, first_batch, total)` produces:

```text
first batch 1.2 ms · total 3.4 ms
pipeline 0  wall 1.1 ms  cpu 2.0 ms  2 workers  memory high water 1.5 MiB
pipeline  operator  name              time     output rows  <non-zero extra metrics…>
       0         3  SCAN_NODE_TABLE   0.8 ms        1,024   …
```

Times in ms with one decimal (µs below 0.1 ms), counts with thousands separators, bytes in
binary units. Extra metric columns are the operator metrics that are non-zero for some
operator, in table order. The pane keeps only the latest profile.

### D8. Memory pane and closing the result

The memory worker converts `memory_status()` to rows on the worker and posts them;
`memory_summary(rows)` (the status bar text, now from rows) and `memory_lines(rows, shown)`
(the pane) are pure. `shown` is the grid's row count, batch count, and
`sum(batch.get_total_buffer_size())`, computed on the event loop from the grid's batches.
The pane lists budget, query limit, reserved bytes; one line per pool with current,
high-water, and share bytes (and wait and denial counts when non-zero); then each
`CLIENT_RESULTS` holder with its bytes. Activating the Memory tab triggers a memory read.

`F8` while idle calls `grid.clear()` (drops every batch reference; the result itself is
already closed by the worker) and triggers a memory read; while running it only sets the
status message. Batches are released by reference count when the grid drops them, as the
change 41 replacement test already relies on.

### D9. Support matrix and architecture map

`PYTHON_EMBEDDING`'s scope names `Database.catalog`, `Database.completions`,
`Connection.explain`, and the opt-in profile with `QueryResult.get_profile`; `PYTHON_TUI`'s
names completion, the schema browser, and the explain, profile, and memory panes with
closing the shown result, the context help line, and the key map. Regenerate `support-matrix.json` and `build-manifest.json`; update
both rows of `docs/not-for-humans/architecture-map.md`. Add `LBJ-python-profile-unavailable`
to `errors.py` and to whatever table test lists Python codes.

### D10. Help line, key map, and focus regions

**One key table.** `keys.py` holds a tuple of `Key` records, the TUI's equivalent of the
CLI's `OPTIONS` table: `keys` (Textual key names, first one displayed), `action`,
`description` (people-facing, short: "Run", "Cancel", "Insert name"), `region` (`EDITOR`,
`COMPLETION`, `RESULTS`, `SCHEMA`, `PANE`, or `GLOBAL`), `help_rank` (position in the help
line, or `None` when only in the key map), and `priority`. `TuiApp.BINDINGS` is built from
the `GLOBAL` and `COMPLETION` rows, `SchemaTree`/`ResultGrid`/pane bindings from their
rows, all with `show=False`. Keys that a Textual widget already owns (`TextArea` editing and
copy, `ScrollView` and `Tree` movement) appear in the table as display-only rows
(`action=None`) so the key map and help line can name them; they never become bindings.
A test checks both directions: every binding the app, screen, and our widgets declare
(collected from `BINDINGS` of the classes, Textual's own `TextArea` editing keys excepted) is
in the table for its region, and every table row with an action is bound.

**Regions.** The region of a moment is `COMPLETION` while the menu is open, otherwise the
region of the focused widget (`CypherEditor` → `EDITOR`, `ResultGrid` → `RESULTS`,
`SchemaTree` → `SCHEMA`, the Explain/Profile/Memory scroll containers → `PANE`). The app
watches `App.focused` (`Screen.focused` changes and the menu's open state) and refreshes
the help line on each change.

**Help line.** The pure `help_line(entries, width)` joins
`description: key` entries with ` | ` in `help_rank` order: the region's ranked rows, then
the ranked `GLOBAL` rows, and finally `Keybindings: ?` (`F1` in the editor, where `?` is
text). When the text exceeds `width`, entries are dropped from the end of the ranked list,
never the last one. `HelpLine` is a one-row `Static` docked at the bottom, below the status
bar; it renders through `rich.text.Text` with keys in the accent color, never as markup.
Textual's `Footer` is removed: it lists every shown binding of the focus chain without
priorities and cannot end in a fixed entry.

Editor help line, for example: `Run: ctrl+r | Cancel: esc | Complete: ctrl+space |
Explain: f3 | Schema: f2 | Next tab: f7 | Focus: f6 | Quit: ctrl+q | Keybindings: f1`.

**Key map.** `F1` (app binding, everywhere) and `?` (bound on `ResultGrid`, `SchemaTree`,
and the panes only, so the editor still types `?`) push `KeyMapScreen`, a `ModalScreen`
with a scrollable two-column list: a heading for the region the key was pressed in and its
rows, then a "Everywhere" heading with the `GLOBAL` rows, from the same table. Its own
bindings `escape`, `q`, `question_mark`, `f1` dismiss it; focus returns to the widget that
had it because Textual restores focus when a screen pops. App bindings with
`priority=True` (`Esc`, `Ctrl+C`, `Ctrl+Q`, and the completion keys) would still fire over a
modal, so each of those actions first checks `isinstance(self.screen, KeyMapScreen)`: `Esc`
dismisses the key map, the others do nothing (`Ctrl+Q` still quits, which is acceptable and
listed). No filtering or search inside the key map (lazygit's `/`); the lists are short.

**Focus.** `F6`/`Shift+F6` are app bindings that cycle over
`[editor, schema tree if displayed, the active tab's content]` and wrap. Textual's default
`Tab`/`Shift+Tab` focus cycling stays where widgets do not consume `Tab`; in the editor
`Tab` indents (or inserts a completion), so `F6` is the documented way out.

Alternatives: Textual's built-in `HelpPanel` (`action_show_help_panel`) — a side panel of
the focused widget's bindings, not a modal key map, and it shows Textual's internal
bindings with their own descriptions; the stock `Footer` — see above.

### D11. Emacs-style keys

Alternatives are extra key names on the same `Key` rows of D10 (`keys=("down", "ctrl+n")`),
so the key map lists them together and the help line shows the first. Keys a Textual widget
already binds identically (`TextArea`: `ctrl+a`, `ctrl+e`, `ctrl+d`, `ctrl+k`, `ctrl+u`,
`ctrl+w`, `alt+backspace`) are display-only rows. The rest are bindings on `CypherEditor`
(not app-level, so other regions keep their own meaning) calling `TextArea`'s existing
actions: `ctrl+f`/`ctrl+b` → `cursor_right`/`cursor_left`, `alt+f`/`alt+b` →
`cursor_word_right`/`cursor_word_left`, `alt+less_than_sign`/`alt+greater_than_sign` →
document start/end, `ctrl+h` → `delete_left`, `alt+d` → `delete_word_right`, `ctrl+underscore`
→ `undo`, `ctrl+g` → the app's `Esc` action. `ResultGrid`, `SchemaTree`, the panes,
`CompletionMenu`, and `KeyMapScreen` get `ctrl+n`/`ctrl+p`, `alt+<`/`alt+>`, and for the grid
and panes `ctrl+f`/`ctrl+b`, `ctrl+v`/`alt+v` mapped to their scroll actions.

**Up/Down and history (readline).** Change 41 bound `ctrl+p`/`ctrl+n` to history. Readline
treats `Up`/`C-p` as previous history, and a multi-line editor needs them for movement, so
the editor does what IPython and prompt_toolkit do: `up`/`ctrl+p` move up, and on the first
line recall the previous entry; `down`/`ctrl+n` move down, and on the last line recall the
next one. `alt+p`/`alt+n` recall from any line. `History` gains a draft: the first recall
saves the buffer, and moving past the latest entry restores it instead of an empty
buffer. A recall puts the cursor at the end of the buffer, so a further `Up` walks up the
recalled statement before it reaches older history, like prompt_toolkit.

**Kill and yank.** Readline's `C-y` pastes the last killed text; `TextArea` binds `ctrl+y`
to redo and its kill keys do not keep the text. `CypherEditor` overrides the kill actions
(`delete_to_end_of_line`, `delete_to_start_of_line`, `delete_word_left`, `delete_word_right`)
to record the removed text in a one-entry kill buffer, appending (or prepending for leftward
kills) when the previous action was also a kill, as readline does; `ctrl+y` inserts it.
There is no kill ring rotation (`M-y`) and no link to the system clipboard. Redo moves to
`ctrl+shift+z`, reported by terminals with the kitty keyboard protocol, and stays in the
key map; `Ctrl+_` undoes as in readline.

**Conflicts kept or moved.**
- `Ctrl+T` transposes characters in the editor (readline), so the next-tab key is `F7`;
  the F-keys now run `F1` key map, `F2` schema, `F3` explain, `F4` codegen, `F5` run, `F6`
  focus, `F7` next tab, `F8` close result.
- `Ctrl+R` stays the run key from change 41; readline's reverse incremental search is not
  offered (a later change could add it with its own key).
- `Ctrl+C` keeps change 41's meaning (cancel, otherwise copy); `Ctrl+V` in the editor stays
  paste, and is page down only in read-only regions.
- `Ctrl+L` (clear screen), `C-x` chords, and `M-y` are not bound.

Alternative: a vi or emacs mode switch. Rejected: one key set, with alternatives that do not
clash, needs no setting.

## Risks / Trade-offs

- [Priority bindings on `Up`/`Down`/`Tab`/`Enter` run an app action per keystroke] → the
  action checks one flag and raises `SkipAction`; pilot tests cover typing `Enter`, arrows,
  and `Tab` indentation with the menu closed.
- [Overlay placement differs between Textual releases] → Textual is pinned; tests assert
  menu content and insertion, never its screen position.
- [The profile appears slightly after the end of stream] → bounded retry up to
  `CANCEL_WAIT_SECONDS`; a timeout makes `get_profile` raise, never the read.
- [A completion request per pause costs a Java parse] → 0.15 s debounce, statement-sized
  text, and at most one worker in flight per group; stale answers are dropped, not shown.
- [Explain with `codegen=True` compiles stages and can take long] → it runs on a worker; the
  interface stays responsive; it cannot be cancelled, and quit does not wait for it beyond
  closing the database, which Java bounds.
- [The key table and the real bindings drift apart] → bindings are built from the table,
  and a test compares the declared bindings of every TUI class against it.
- [Priority app bindings fire while the key map is open] → each priority action checks for
  the key map screen first; a pilot test presses `Esc` with the key map open during a run.
- [`Shift+F6` is not reported by some terminals] → `F6` alone cycles every region; the
  reverse direction is a convenience.
- [Terminals report `Alt` keys as an `Esc` prefix, and some never report `Ctrl+Shift+Z`] →
  the implementation checks Textual's key names for `alt+f`, `alt+<`, `ctrl+_`, and
  `ctrl+h` in the pinned version and with a real terminal; the `Esc` priority binding must
  not swallow an `Esc`-prefixed `Alt` key, which a pilot test covers; redo also stays
  reachable through the key map description and `super+y` where reported.
- [Up on the first line replacing the buffer surprises users] → the unsaved buffer comes
  back with `Down` past the latest entry, as in IPython.
- [Profile pane omits prepare-phase times] → stated in the Non-Goals; a later change can add
  a phase table to `ClientSession` if wanted.
