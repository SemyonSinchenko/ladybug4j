# Design

## Context

See proposal.md for the motivation and specs/ for the binding behavior. State this change
builds on:

- `ClientSession` already offers everything the TUI needs: `cancel(handle)` is
  non-blocking from any thread and works for prepared, running, streaming, and exported
  handles; the exported `ArrowArrayStream` yields batches one by one; `memoryStatus` exports
  the `section`/`name`/`pool`/`metric`/`value` table. No Java behavior changes here.
- The public Python API (change 39/40) has none of these as public calls. `execute`
  blocks until the first batch is ready (`ClientSession.run`), so a client cannot get a
  `QueryResult` to close while a slow query is still in `execute`. Tests reach memory status
  only through `_bridge.memory_status` in `conftest.py`.
- `QueryResult.close()` called from one thread while another thread is inside
  `RecordBatchReader.read_next_batch()` closes the pyarrow reader under the read. Today no
  caller does that; the TUI would.
- `_interrupt.call` routes Java calls made on the main thread through daemon workers so
  Ctrl-C works. Textual runs its event loop on the main thread and puts the terminal into
  raw mode, so Ctrl-C arrives as a key, not as SIGINT.
- The one-file `ladybug4j-cli` is built by `make cli-py` from `requirements-cli.lock`, a
  jlink-trimmed JRE, and PyInstaller.
- Textual 8.2.8 is the newest release on 2026-10-30. Its `TextArea` highlights only through
  tree-sitter (`_build_highlight_map`, a private method that fills
  `self._highlights[row]` with `(start_byte, end_byte | None, highlight_name)` tuples, and
  that Textual calls after every edit and document change). It depends on Pygments and Rich.
  There is no maintained tree-sitter Cypher grammar wheel; Pygments has
  `pygments.lexers.graph.CypherLexer`.

## Goals / Non-Goals

**Goals:**

- The TUI is a pure client of the public API; whatever it needs is a public call that
  library users get too.
- The interface thread never calls a blocking Java operation.
- Result memory stays bounded by `max_rows` and by "one result at a time".

**Non-Goals:**

- On-demand fetching while scrolling. With the row cap (default 10,000) the TUI reads the
  capped result eagerly on its worker and keeps the batches; fetching per scroll would keep
  a query paused mid-stream for as long as the user looks at it, for no memory benefit
  below the cap.
- Several editor tabs or files; open/save of buffers. "Multi-statement buffer" means one
  buffer holding several `;`-separated statements.
- Completion, explain, schema, profile, and memory panes (change 42). A row cap for the
  REPL or `-c`/`-f`.
- Copying grid cells to the clipboard, sorting, or filtering in the grid.

## Decisions

### D1. Public API additions

**`Connection.interrupt()`** (named after the upstream kuzu/Ladybug Python
`Connection.interrupt`). The connection keeps, under its existing lock, a set of handles
that are inside `execute` (added right after `prepare`, removed when `execute` returns or
fails) next to its existing weak set of results. `interrupt()` snapshots both and calls
`_bridge.cancel(session, handle)` for each in-flight handle and each result whose stream has
not ended, swallowing `Ladybug4jError` (a handle may close concurrently). It never waits and
never closes. On a closed connection it returns. `cancel` on a `PREPARED` handle makes the
following `run` fail with the cancellation diagnostic, so an interrupt between `prepare`
and `run` is not lost.

`interrupt()` calls Java directly, not through `_interrupt.call`: `ClientSession.cancel`
does not block, and the TUI calls it from the event loop.

Java alone does not make an interrupted result fail, found during implementation:
`ResultStream.cancel()` is a no-op once production ended, so cancelling an exported handle
whose batches are all queued changes nothing, although the `ClientSession.cancel` Javadoc says
every later batch request fails. And a cancel between `run` and `exportStream` turns the handle
`CANCELLED`, so the export fails with `LBJ-client-invalid-state`. Without changing Java, the
Python side therefore holds the spec itself: `interrupt()` sets an `interrupted` flag on each
unfinished result's state, which makes its next read raise `LBJ-processor-execution-cancelled`,
and remembers the in-flight handles it reached; `execute` reports an export failure of such a
handle as `LBJ-processor-execution-cancelled`, and marks a result built after the interrupt as
interrupted. The Javadoc mismatch is left for a later change to resolve.

**`QueryResult.read_next_batch()`.** Shares the `_consume` gate with the whole reads, with
a mode: the first `read_next_batch` sets mode `BATCHES`; further `read_next_batch` calls are
allowed; a whole read after any read, or `read_next_batch` after a whole read, raises
`LBJ-python-result-consumed`. Each call goes through `_interrupt.call(self._read_next,
self._cancel)` like `read_all`. At the end of the stream it marks the state ended, closes
the result, and returns `None`; once ended it keeps returning `None`. Errors are mapped by
the existing `stream_error`.

**Close concurrent with a read.** `_ResultState` gains a read lock held around each
`reader.read_next_batch()`. `close()` first cancels (as today), then tries to take the read
lock with a timeout of `_interrupt.CANCEL_WAIT_SECONDS`; once it has it, it closes the
reader. If the wait times out, it sets a `close_pending` flag and the reading thread closes
the reader when its read returns. This makes `close()` from any thread safe, which the TUI's
quit path needs, without the TUI having to coordinate threads itself.

**`Database.memory_status()`.** Allocates an `ArrowArrayStream`, calls
`_bridge.memory_status`, imports it with the existing `_import_stream`, and returns
`read_all()` as a `pyarrow.Table`; on import failure it releases the struct as `_export`
does. The helper that does this moves from `connection.py` into `_stream.import_filled`, so
`Database` and `Connection` use one import path. `conftest.client_results` and
`memory_budget` switch to the public call.

Alternative: expose a `QueryResult.cancel()` instead of `Connection.interrupt()`.
Rejected: there is no `QueryResult` while `execute` is still blocked in `run`.

### D2. Module layout

```text
python/src/ladybug4j/tui/
├── __init__.py     # run(database, max_rows, state_dir=None) -> None; TuiApp is not exported
├── app.py          # TuiApp(App): layout, bindings, query worker, memory worker, quit
├── editor.py       # CypherEditor(TextArea): Pygments highlighting, statement at cursor
├── statements.py   # split/locate statements from Pygments tokens (pure, no Textual)
├── grid.py         # ResultGrid(ScrollView): Line API over Arrow batches
├── history.py      # History: bounded, persisted, de-duplicated against the last entry
└── status.py       # StatusBar(Static) and the pure memory-summary function
```

`cli.py` imports `ladybug4j.tui` lazily, only for `--tui`, after the JVM-free checks. The
TUI receives an open `Database` from the caller and opens one `Connection` itself. Quitting
closes the shown result, that connection, and the database, as the spec's "Quit releases
everything" requires; the CLI's own `with` block then closes the database again, which is a
no-op. Tests construct `TuiApp` directly with a database and a temporary state directory.

The architecture test gains a rule for `tui/**`: the only allowed `ladybug4j` imports are
`import ladybug4j` and `from ladybug4j import <public name>` where the name is in
`ladybug4j.__all__`; relative imports are allowed only between `tui` modules. `jpype`,
`java*`, `_bridge`, and every other `_`-prefixed module are violations. Planted-import tests
cover `_bridge`, `jpype`, and `.._jvm`.

### D3. Highlighting and statements

Pygments' `CypherLexer` (Neo4j 3.3) has no `/* */` comments and reports arithmetic
operators as error tokens, so a `;` inside a block comment would end a statement. A small
subclass, `statements.LadybugCypherLexer`, adds a block-comment rule and a decimal-number rule
before the inherited rules and an operator rule after them; both the editor and the statement
splitter use it.

`CypherEditor` subclasses `TextArea` (language `None`, the built-in `monokai` theme) and
overrides `_build_highlight_map`. It lexes the document with that lexer (`get_tokens_unprocessed`,
which yields character offsets), maps token types to Textual highlight names
(`Keyword` → `keyword`, `String` → `string`, `Number` → `number`, `Comment` → `comment`,
`Operator` → `operator`, `Name.Variable`/`Name.Label` → `variable`/`type`), and writes
per-row tuples. Textual converts those columns from UTF-8 bytes to code points at render
time, so the override converts each line's character offsets to byte offsets. The whole
buffer is relexed per edit; buffers are query-sized, so this stays far below a frame.

Overriding a private method is pinned by tests, not hoped for: a unit test asserts the
highlight names of a sample query, including a non-ASCII string, so an upgrade of Textual
that changes the hook fails the suite. Textual is pinned exactly.

`statements.py` uses the same lexer: a `;` token outside `String` and `Comment` tokens ends
a statement. `statement_at(text, offset)` returns the stripped statement text (without its
`;`) containing the offset, or the preceding statement when the cursor sits after the last
`;` on whitespace. Empty or comment-only → `None`. This is editor presentation, not engine
parsing: the engine still parses exactly the text it gets.

Alternatives: a tree-sitter Cypher grammar (no maintained wheel; native build in the
executable); asking the engine's ANTLR lexer over the bridge (a Java round trip per
keystroke; change 42 uses the engine for completion where the grammar matters).

### D4. Execution, cancellation, and the row cap

Bindings (shown in the footer): `Ctrl+R` and `F5` run; `Esc` cancel; `Ctrl+C` cancel when
running, otherwise the `TextArea` copy action; `Ctrl+P`/`Ctrl+N` previous/next history
entry; `Ctrl+Q` quit. Ctrl+Enter is not used because most terminals do not report it.

The query worker is a Textual thread worker (`@work(thread=True, exclusive=True,
group="query")`). The app keeps a `running` flag set on the event loop before the worker
starts, so a second run key is refused with a status message. The worker:

1. closes the previous result if still open and posts "clear grid" (drops the batches);
2. `result = connection.execute(statement)`, then a loop of `read_next_batch()`: each batch
   is posted to the grid as a Textual message (`post_message` is thread-safe and never
   waits, unlike `call_from_thread`, which would leave the worker in an unbounded wait on the
   event loop);
3. the outcome is `cut` when a batch had to be sliced to the remaining cap, or when the cap
   was reached exactly and one more read returned a batch instead of `None`; the result is
   then closed, which cancels the rest. A result of exactly `max_rows` rows is `done`;
4. records `perf_counter` times for first batch and end, and posts the final state;
5. maps `QueryCancelledError` to `cancelled`, any other `Ladybug4jError` to `failed` with
   `code: message`, and always closes the result in `finally`.

`Esc` and `Ctrl+C` are priority bindings, because `TextArea` uses `Esc` to move focus and
`Ctrl+C` to copy. `Esc` with nothing running does nothing; `Ctrl+C` with nothing running
raises `SkipAction`, so the editor's copy runs. `Ctrl+P` is free because the command palette is
disabled. The app's own state fields avoid Textual's private names (`App._running`,
`MessagePump._closed`).

`Esc`/`Ctrl+C` while running call `connection.interrupt()` on the event loop and set the
status to "cancelling"; the worker observes the cancellation from `execute` or
`read_next_batch`. Cancel latency is therefore the engine's cancel latency.

Quit: if a query runs, `interrupt()`, wait for the worker for at most
`CANCEL_WAIT_SECONDS` by polling on the event loop, drop the grid's batches (messages still
in flight are ignored from then on), close the result, the connection, and the database off
the event loop, and exit. If the wait times out, `QueryResult.close()` from D1 is still safe.

### D5. Results grid

`ResultGrid` is a `ScrollView` using the Line API (`render_line(y)`), so Textual asks only
for visible lines. It holds the list of batches and an `array('q')` of row-start offsets;
a row maps to `(batch, index)` by `bisect`. A line renders the visible row by converting
only its visible columns with `batch.column(c)[index].as_py()`, formatted by type: integers
and floats with `str`, strings as is (control characters escaped), temporal values with
their ISO text, others via a pyarrow cast to string. Nulls render as a dim italic `null`;
empty strings render as nothing. Column widths come from the header and the first 200 rows,
and integer columns also from each batch's minimum and maximum (`pyarrow.compute.min_max`, two
scalars per column and batch), so later wider numbers are not cut; widths are capped at 40
cells with an ellipsis; the virtual width is their sum, so horizontal scrolling
works. A conversion counter on the grid is the test seam for "only drawn cells are
converted".

Alternative: Textual `DataTable`. Rejected: it stores every row as Python objects, which is
exactly what the proposal rules out.

### D6. Status bar and memory summary

`StatusBar` shows `state · elapsed · rows · memory`. Elapsed ticks with
`set_interval(0.1)` while running. Rows read so far, then the final count; a cut shows
`first 10,000 rows`. Memory: `reserved / budget` from the `BUDGET` rows (`total_bytes`,
`budget_bytes`) and `results` from the `CLIENT_RESULTS` `POOL` row `current_bytes`, in
binary units. A pure function turns a memory-status table into that text and is unit-tested
on hand-built tables.

Memory status is read by a second thread worker (`group="memory"`, exclusive), triggered
once at start, after each query ends, and every second while a query runs. It never runs on
the event loop because it is a Java call.

### D7. History

`History` keeps a list in memory and appends to
`$XDG_STATE_HOME/ladybug4j/tui-history` (default `~/.local/state/ladybug4j/tui-history`) as
JSON Lines, one statement per line, so multi-line statements survive. At start it reads the
file and keeps the latest 1,000; when the file exceeds 2,000 lines it is rewritten with the
latest 1,000. Read and write errors are logged through the package logger and ignored. The
TUI takes a `state_dir` argument so tests never touch the real home directory.

### D8. CLI integration

- `--tui` joins the `-c`/`-f` mutually exclusive group (a mode, not an option-table row).
- `--max-rows` is a row in `OPTIONS` (target text "TUI result row cap"), parsed as a
  positive int, default 10,000. `parse_args` rejects `--max-rows` without `--tui`, and
  `--output` with `--tui`; to tell an explicit `--output` from the default, the `--output`
  default in argparse becomes `None` and the table's displayed default stays `table`.
- Before starting the JVM, `--tui` checks `importlib.util.find_spec("textual")`; missing →
  `LBJ-python-optional-dependency` naming `pip install 'ladybug4j[tui]'`, exit 2.
- `ladybug4j-tui` is `ladybug4j.cli:tui_main`, which calls `main` with `--tui` inserted and
  a parser whose `prog` is `ladybug4j-tui` and which has no `-c`/`-f`/`--tui`/`--output`.
  `--help` of both commands comes from the same table.
- `CliConfig` gains `tui: bool` and `max_rows: int`.

### D9. Dependencies and lockfiles

- `pyproject.toml`: `tui = ["textual==8.2.8"]` under optional dependencies (re-checked
  for a newer release when the task runs, and then pinned exactly), plus the
  `ladybug4j-tui` script.
- `requirements-dev.in`/`.lock`: the dev environment installs the `tui` extra, so the
  pytest suite runs the TUI tests. The "Textual absent" scenario makes
  `importlib.util.find_spec("textual")` report `None` with `monkeypatch` and calls
  `cli.main` in-process, like the pandas/polars absent tests block their imports; the
  check runs before any JVM call.
- `requirements-cli.in`/`.lock`: adds the `tui` extra; both executables are built from this
  one lock and one venv. An extra cannot be named inside a `.in` file without listing the
  package itself, so both locks name it as `--extra tui` in their `uv pip compile` command, and
  the `.in` files say so in their header comment. All locks regenerated with `uv pip compile --generate-hashes
  --python-version 3.11`, and `checkPythonLockfiles` keeps enforcing exact pins and hashes.
- Pilot tests are plain sync tests that call `asyncio.run(...)` around
  `app.run_test()`; no pytest-asyncio dependency.

### D10. `make python-tui`

The Makefile's shared steps of `$(CLI_EXECUTABLE)` (wheel, venv from
`requirements-cli.lock`, jlink JRE) move into a `cli-py-prepare` step that both executable
recipes run; the venv and JRE live once under `build/cli-py/`. `python-tui` runs PyInstaller
with `--name ladybug4j-tui`, the same `--collect-data ladybug4j` and runtime hook, and for
Textual's lazy imports `--collect-submodules textual --collect-data textual
--hidden-import pygments.lexers.graph`, on a new entry script
`python/pyinstaller/ladybug4j_tui.py` calling `tui_main()`. Output:
`build/cli-py/dist/ladybug4j-tui`. `make help` lists it. `ladybug4j-cli --tui` also works
because the shared venv contains Textual; the extra size (a few MB) is accepted for one
lock. No install target is added for the TUI executable. The collect and hidden-import flags
live in one `PYINSTALLER_TUI_FLAGS` variable given to both executables, so `ladybug4j-cli
--tui` finds Textual's lazily imported modules too. The Gradle `pythonWheel` task gains its
source inputs (`src`, `pyproject.toml`, `hatch_build.py`); without them it stayed up to date
after Python changes, and the executables packed a stale wheel.

### D11. Support matrix

`MainContracts` gains `PYTHON_TUI` (`python`/`Tui`, `LBJ-python-tui`, PARTIAL, scope:
Textual TUI with highlighted multi-statement Cypher editor and persisted history, Arrow
batch results grid capped at a row limit, worker-thread execution with cancel, status bar
with timing, rows, and memory). `PYTHON_EMBEDDING`'s scope names `Connection.interrupt`,
`QueryResult.read_next_batch`, `Database.memory_status`, and the `tui` extra;
`PYTHON_CLI`'s names `--tui`, `--max-rows`, and `ladybug4j-tui`. Regenerate
`support-matrix.json` and `build-manifest.json`. If `errors.py`'s table test requires the
new diagnostic, it is added there.

## Risks / Trade-offs

- [The highlighting override relies on a private Textual method] → Textual pinned exactly;
  a highlight unit test fails on any change of the hook; the fallback is no highlighting,
  never wrong query text.
- [Pilot tests with a real JVM are slow or flaky under full-suite load] → one session JVM
  from `conftest`, small fixtures, explicit `pilot.pause`/wait-for-state helpers with
  bounded timeouts instead of sleeps; cancellation tests use `_blocking.BlockedDatabase`
  with a short memory-wait timeout, because a cancel does not wake a memory wait.
- [Cancel latency depends on the engine] → the status bar shows "cancelling" until the
  worker confirms; quit is bounded by `CANCEL_WAIT_SECONDS`.
- [`ScrollView` Line API rendering differs between Textual releases] → pinned version; grid
  tests assert rendered text of specific rows rather than screenshots.
- [Both executables bundle Textual] → accepted; one lock and one venv are simpler than two.
- [The row cap hides rows silently] → the status bar always states the cut and its size.
