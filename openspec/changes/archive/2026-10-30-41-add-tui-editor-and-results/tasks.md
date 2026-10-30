# Tasks

## 1. Dependencies

- [x] 1.1 Check for a newer Textual release than 8.2.8 and pin the newest exactly as the `tui` extra in `pyproject.toml` (design D9); add the extra to `requirements-dev.in` and `requirements-cli.in`; regenerate `requirements.lock`, `requirements-dev.lock`, and `requirements-cli.lock` with `uv pip compile --generate-hashes --python-version 3.11`; verify `timeout 300s ./gradlew checkPythonLockfiles --no-daemon` passes, `requirements.lock` does not contain textual, and a fresh dev venv imports `textual` and `pygments.lexers.graph.CypherLexer`

## 2. Public API additions (python/embedding delta)

- [x] 2.1 Move the stream-struct import into one shared helper and add `Database.memory_status()` (design D1); switch `conftest.client_results` and `memory_budget` to the public call; verify new tests for the budget and pool rows, an unread result's `CLIENT_RESULTS` holder appearing and disappearing, the table outliving the database, and `LBJ-python-database-closed` pass, and `test_architecture.py` still passes
- [x] 2.2 Add `QueryResult.read_next_batch()` with the shared consume gate and its `BATCHES` mode, sticky end, close at end, and `_interrupt.call` wrapping (design D1); verify tests for batches equal to `get_as_arrow()` with the stream's buffer addresses, sticky `None`, read after close raising `LBJ-processor-execution-cancelled`, mixed reads raising `LBJ-python-result-consumed`, batches outliving the database, and SIGINT during `read_next_batch` (child-process test like the existing interrupt tests) pass
- [x] 2.3 Make `QueryResult.close()` safe against a concurrent `read_next_batch` on another thread with the read lock, bounded wait, and `close_pending` hand-off (design D1); verify a stress test that closes a result from a second thread while the first waits for a batch of a blocked query (`_blocking.BlockedDatabase`) ends with no crash, the reader closed exactly once, and the live-export count back at its baseline, over a fixed-seed loop
- [x] 2.4 Add `Connection.interrupt()` with in-flight handle tracking (design D1); verify tests for interrupt during `execute` from another thread (raises `QueryCancelledError` within the bound, no `CLIENT_RESULTS` holder left), interrupt of a partly read result, no effect with nothing running, only the own connection's results affected, and a closed connection; plus the bridge stress cases the guide asks for that touch this path: interrupt racing `execute` start (seeded loop) and release from a foreign thread after interrupt, all ending at the baseline live-export count
- [x] 2.5 Update public docstrings of `Database`, `Connection`, and `QueryResult` (written for people) and `ladybug4j.__all__` if needed; verify `timeout 900s ./gradlew pythonTest --no-daemon` passes with the full existing suite

## 3. TUI building blocks (no JVM)

- [x] 3.1 Add `tui/statements.py` (design D3) and its unit tests: statement at cursor across lines, `;` in strings and comments, cursor after the last `;`, selection handled by the caller, whitespace- and comment-only statements returning `None`, non-ASCII text; verify they pass
- [x] 3.2 Add `tui/editor.py` `CypherEditor` with the Pygments highlight override (design D3); verify a pilot test that loads `MATCH (p:Person) WHERE p.name = 'x' RETURN p.age + 1 // note` and a non-ASCII string literal and asserts the keyword, string, number, and comment highlight names at the right code-point ranges
- [x] 3.3 Add `tui/history.py` (design D7) with tests over a temporary state directory: append, de-duplicate against the last entry, multi-line entries, 1,000-entry cap with rewrite above 2,000 lines, reload after restart, and an unwritable directory logged and ignored; verify they pass
- [x] 3.4 Add `tui/status.py` with the pure memory-summary and status formatting functions (design D6); verify unit tests over hand-built memory-status tables and each state (idle, running, done, cut, cancelled, failed) pass
- [x] 3.5 Add `tui/grid.py` `ResultGrid` over Arrow batches (design D5); verify pilot tests on in-memory pyarrow batches: the first row of the second batch renders that batch's first row, null and empty string render differently, an empty result shows only the header, horizontal scroll reaches the last column, and the conversion counter for a 10,000-row result in a 20-row viewport stays within visible rows × columns plus the 200-row width sample

## 4. TUI application (python/tui spec)

- [x] 4.1 Add `tui/app.py` `TuiApp` and `tui/__init__.py` `run(...)` with the layout, footer bindings, query worker, memory worker, and quit path (design D2, D4, D6); verify pilot tests on the committed fixtures: start screen, run of the statement at the cursor and of a selection, nothing to run, rows and exact count in the status bar, syntax error and unsupported-feature display with the editor unchanged and the next statement working, and second run key refused while running
- [x] 4.2 Implement cancellation with `Esc` and `Ctrl+C` through `Connection.interrupt()`; verify pilot tests with `_blocking.BlockedDatabase` (short memory-wait timeout): cancelled state with elapsed time, no rows and no `CLIENT_RESULTS` holder of the query, typing works and elapsed time advances during the run, `Ctrl+C` does not quit, `Esc` with nothing running changes nothing, and a following query works
- [x] 4.3 Implement the row cap; verify pilot tests on the 131,080-row CSR fixture with `max_rows=10_000` (exactly the stream's first 10,000 rows, cut notice, result closed) and with a result below the cap (no cut notice)
- [x] 4.4 Implement result release on replacement and on quit; verify pilot tests that ten multi-batch queries leave `CLIENT_RESULTS` holders of at most the latest query with current bytes not above one such query, that quitting with a result shown closes result, connection, and database (the TUI is given a database the test then checks), and that the live-export count returns to its baseline; and that the memory summary changes during a run longer than two seconds
- [x] 4.5 Extend `test_architecture.py` with the TUI rule (design D2); verify it passes on the real tree and fails on planted `from ladybug4j import _bridge`, `import jpype`, and `from .. import _jvm` in a TUI module, naming that module and line

## 5. CLI and console script (python/cli delta)

- [x] 5.1 Add `--tui` to the mode group, the `--max-rows` option-table row, the `--output` explicit-value detection, `CliConfig.tui`/`max_rows`, and the pre-start checks (design D8); verify `test_cli_options.py` table-driven mapping includes `--max-rows`, `--help` lists it with its default and no target, and `--tui` with `-c`/`-f`, with `--output`, `--max-rows` without `--tui`, and invalid `--max-rows` values all exit 2 with no JVM started
- [x] 5.2 Implement the Textual-absent check and the `--tui` run path that opens the database, prints opening errors as one line with exit 1, and runs the TUI; verify an in-process test with `find_spec("textual")` patched to `None` (one `LBJ-python-optional-dependency` line containing `ladybug4j[tui]`, exit 2, no JVM call) and a child-process test that `ladybug4j MISSING --tui` exits 1 with one error line
- [x] 5.3 Add `cli.tui_main` and the `ladybug4j-tui` script in `pyproject.toml` (design D8); verify tests that `ladybug4j-tui --help` comes from the same table without `-c`/`-f`/`--tui`/`--output`, that `-c` is a usage error with exit 2, and that the parsed configuration equals that of `ladybug4j DB --tui` for the same options
- [x] 5.4 Verify start-and-quit end to end: a child-process test runs `ladybug4j DB --tui` under a pseudo-terminal (`pty`, bounded timeout) on a committed fixture, sends the quit key, and asserts exit status 0

## 6. One-file TUI executable

- [x] 6.1 Factor the shared wheel/venv/JRE steps of the `cli-py` recipe and add the `python-tui` target, its `make help` line, and `python/pyinstaller/ladybug4j_tui.py` (design D10); verify `make cli-py` still produces a working `ladybug4j-cli` (`--help`, one `-c` query on a fixture)
- [x] 6.2 Build `make python-tui`; verify `build/cli-py/dist/ladybug4j-tui --help` exits 0 without a JVM, and that the executable started under a pseudo-terminal with `JAVA_HOME` unset on a committed fixture runs one statement, shows its rows, and exits 0 on the quit key (bounded `timeout`; report the executable size)

## 7. Support matrix and integration

- [x] 7.1 Add `MainContracts.PYTHON_TUI` and update the `PYTHON_EMBEDDING` and `PYTHON_CLI` scope texts (design D11); regenerate `support-matrix.json` and `build-manifest.json`; verify the support-matrix consistency test and the `errors.py` table test pass
- [x] 7.2 Run `git diff --check`, `timeout 600s ./gradlew checkFormat --no-daemon`, and `timeout 600s ./gradlew check --no-daemon`, and verify both gates pass (rerun the known flaky tests alone before blaming the change)

## Workflow follow-up

- Run `/openspec-verify-change`, then archive the change and sync the `python/tui`, `python/embedding`, and `python/cli` deltas.
- The maintainer commits from the host; confirm `git status --porcelain` shows nothing of the change left untracked.
